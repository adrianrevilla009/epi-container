package dev.epi.controlplane;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What each project cost, estimated from how long its containers ran and what the AI steps reported. */
@RestController
class Costs {

    private static final BigDecimal SECONDS_PER_HOUR = BigDecimal.valueOf(3600);

    /**
     * @param containerCost in US dollars, like {@code aiCost}
     */
    record ProjectCost(
            String source, String project, String runner, long runs, long seconds, BigDecimal containerCost, BigDecimal aiCost) {}

    private final JdbcClient db;
    private final EpiProperties properties;

    Costs(JdbcClient db, EpiProperties properties) {
        this.db = db;
        this.properties = properties;
    }

    /** Of the runs that started in the last {@code days} days. A paused container is not counted. */
    @GetMapping("/v1/costs")
    List<ProjectCost> costs(@RequestParam(defaultValue = "30") int days) {
        return db.sql("""
                with spans as (
                    select run_id, to_state,
                           extract(epoch from coalesce(lead(at) over (partition by run_id order by id), now()) - at) as seconds
                      from run_events
                ), times as (
                    select run_id, sum(seconds) as seconds
                      from spans
                     where to_state in ('PROVISIONING', 'PREPARING', 'RUNNING', 'COLLECTING', 'FAILED')
                     group by run_id
                )
                select source, min(project) as project, runner, count(*) as runs, sum(ai_cost) as ai_cost,
                       coalesce(sum(seconds), 0) as seconds,
                       coalesce(sum(seconds * cpu), 0) as cpu_seconds,
                       coalesce(sum(seconds * memory_bytes / 1073741824), 0) as gb_seconds
                  from runs left join times on run_id = id
                 where created_at > now() - make_interval(days => ?)
                 group by source, runner
                 order by seconds desc
                """)
                .param(days)
                .query((row, n) -> new ProjectCost(row.getString("source"), row.getString("project"), row.getString("runner"),
                        row.getLong("runs"), row.getBigDecimal("seconds").longValue(),
                        containerCost(row.getString("runner"), row.getBigDecimal("cpu_seconds"), row.getBigDecimal("gb_seconds")),
                        row.getBigDecimal("ai_cost")))
                .list();
    }

    /**
     * Refuses more work once this month's estimate reaches the limit. Runs that already started go on,
     * so the limit can be exceeded by what they still use.
     */
    void checkLimit() {
        BigDecimal limit = properties.limits().monthlySpend();
        if (limit == null) {
            return;
        }
        BigDecimal spent = spentThisMonth();
        if (spent.compareTo(limit) >= 0) {
            throw new BadRequestException("This month's runs cost about $" + spent.setScale(2, RoundingMode.HALF_UP)
                    + ", and the limit is $" + limit.toPlainString() + ". Raise EPI_MONTHLY_SPEND to continue");
        }
    }

    private BigDecimal spentThisMonth() {
        BigDecimal ai = db.sql("select coalesce(sum(ai_cost), 0) from runs where created_at >= date_trunc('month', now())")
                .query(BigDecimal.class).single();
        return db.sql("""
                with spans as (
                    select run_id, to_state, greatest(at, date_trunc('month', now())) as start,
                           coalesce(lead(at) over (partition by run_id order by id), now()) as finish
                      from run_events
                )
                select runner, sum(extract(epoch from finish - start) * cpu) as cpu_seconds,
                       sum(extract(epoch from finish - start) * memory_bytes / 1073741824) as gb_seconds
                  from spans join runs on id = run_id
                 where finish > start and to_state in ('PROVISIONING', 'PREPARING', 'RUNNING', 'COLLECTING', 'FAILED')
                 group by runner
                """)
                .query((row, n) -> containerCost(
                        row.getString("runner"), row.getBigDecimal("cpu_seconds"), row.getBigDecimal("gb_seconds")))
                .list().stream().reduce(ai, BigDecimal::add);
    }

    private BigDecimal containerCost(String runner, BigDecimal cpuSeconds, BigDecimal gbSeconds) {
        EpiProperties.Price price = properties.prices().get(runner);
        if (price == null) {
            return BigDecimal.ZERO;
        }
        return cpuSeconds.multiply(price.cpuHour()).add(gbSeconds.multiply(price.gbHour()))
                .divide(SECONDS_PER_HOUR, MathContext.DECIMAL64).setScale(6, RoundingMode.HALF_UP);
    }
}
