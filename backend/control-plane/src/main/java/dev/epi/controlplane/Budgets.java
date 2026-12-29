package dev.epi.controlplane;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Monthly budgets, and {@link Alerts} when half, most or all of one is used. Like {@link Costs}, all of it works
 * with estimates.
 */
@Component
class Budgets {

    private static final List<Integer> STEPS = List.of(100, 80, 50);

    /**
     * @param workspace null for everything
     * @param fixed whether it is EPI_MONTHLY_SPEND, which can only be changed where Epi is started
     */
    record Budget(String workspace, BigDecimal dollars, boolean stops, BigDecimal spent, boolean fixed) {

        int percent() {
            return spent.multiply(BigDecimal.valueOf(100)).divide(dollars, 0, RoundingMode.DOWN).intValue();
        }

        boolean isUsedUp() {
            return stops && spent.compareTo(dollars) >= 0;
        }
    }

    private record Row(UUID workspaceId, String name, BigDecimal dollars, boolean stops) {}

    private final JdbcClient db;
    private final Costs costs;
    private final Alerts alerts;
    private final BigDecimal limit;

    Budgets(JdbcClient db, Costs costs, Alerts alerts, EpiProperties properties) {
        this.db = db;
        this.costs = costs;
        this.alerts = alerts;
        this.limit = properties.limits().monthlySpend();
    }

    List<Budget> all() {
        List<Budget> all = new ArrayList<>();
        if (limit != null) {
            all.add(new Budget(null, limit, true, costs.spentThisMonth(null), true));
        }
        rows().forEach(row -> all.add(budget(row)));
        return all;
    }

    private Budget budget(Row row) {
        return new Budget(row.name(), row.dollars(), row.stops(), costs.spentThisMonth(row.workspaceId()), false);
    }

    private List<Row> rows() {
        return db.sql("""
                select workspace_id, name, dollars, stops from budgets left join workspaces on id = workspace_id
                 order by name nulls first
                """).query(Row.class).list();
    }

    void put(UUID workspace, BigDecimal dollars, boolean stops) {
        if (dollars == null || dollars.compareTo(new BigDecimal("0.01")) < 0 || dollars.compareTo(new BigDecimal("1000000")) > 0) {
            throw new BadRequestException("A budget is between $0.01 and $1,000,000 a month");
        }
        db.sql("""
                insert into budgets (workspace_id, dollars, stops) values (?, ?, ?)
                on conflict (workspace_id) do update set dollars = excluded.dollars, stops = excluded.stops
                """)
                .params(workspace, dollars.setScale(2, RoundingMode.HALF_UP), stops).update();
        markOutdated(workspace);
    }

    void delete(UUID workspace) {
        db.sql("delete from budgets where workspace_id is not distinct from ?").param(workspace).update();
        markOutdated(workspace);
    }

    /** What its alerts say is no longer true once a budget has changed, and new ones can come. */
    private void markOutdated(UUID workspace) {
        db.sql("update alerts set seen = true, outdated = true where scope = ?").param(scope(workspace)).update();
    }

    private static String scope(UUID workspace) {
        return workspace == null ? "all" : workspace.toString();
    }

    /**
     * Refuses new work once a budget that stops is used up. Runs that already started go on, so more than the budget can be spent.
     *
     * @param workspace null for a run that belongs to none
     */
    void check(UUID workspace) {
        costs.checkLimit();
        whatIsUsedUp(workspace).ifPresent(reason -> {
            throw new BadRequestException(reason);
        });
    }

    /** @return why a paid AI request of the workspace must not go out, if one of its budgets says so */
    Optional<String> whatIsUsedUp(UUID workspace) {
        return rows().stream()
                .filter(row -> row.stops() && (row.workspaceId() == null || row.workspaceId().equals(workspace)))
                .map(this::budget)
                .filter(Budget::isUsedUp)
                .map(budget -> "This month's budget of $" + budget.dollars().toPlainString()
                        + (budget.workspace() == null ? "" : " for " + budget.workspace())
                        + " is used up. Raise it on the page Costs to continue")
                .findFirst();
    }

    @Scheduled(fixedDelayString = "${epi.alert-interval}", initialDelayString = "${epi.alert-interval}")
    void raiseAlerts() {
        if (limit != null) {
            raise("limit", new Budget(null, limit, true, costs.spentThisMonth(null), true));
        }
        for (Row row : rows()) {
            raise(scope(row.workspaceId()), budget(row));
        }
        alerts.send();
    }

    /** One alert for the highest step that was reached, once in a month until the budget changes. */
    private void raise(String scope, Budget budget) {
        int percent = budget.percent();
        STEPS.stream().filter(step -> percent >= step).findFirst().ifPresent(step -> {
            String text = "Epi: " + (budget.workspace() == null ? "everything" : "the workspace " + budget.workspace())
                    + " has used " + percent + "% of this month's " + (budget.fixed() ? "limit" : "budget") + ", about $"
                    + budget.spent().setScale(2, RoundingMode.HALF_UP) + " of $" + budget.dollars().toPlainString() + "."
                    + (step < 100 ? "" : budget.fixed() ? " Nothing new starts until next month."
                            : budget.stops() ? " Nothing new starts, and paid AI requests are refused, until next month."
                            : " Nothing is stopped.");
            db.sql("""
                    insert into alerts (scope, month, dollars, percent, text)
                    select :scope, date_trunc('month', now()), :dollars, :step, :text
                     where not exists (select from alerts where scope = :scope and month = date_trunc('month', now())
                                                            and dollars = :dollars and percent >= :step and not outdated)
                    """)
                    .param("scope", scope).param("dollars", budget.dollars()).param("step", step).param("text", text)
                    .update();
        });
    }
}
