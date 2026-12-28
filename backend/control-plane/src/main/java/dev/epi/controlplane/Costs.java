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

    private BigDecimal containerCost(String runner, BigDecimal cpuSeconds, BigDecimal gbSeconds) {
        EpiProperties.Price price = properties.prices().get(runner);
        if (price == null) {
            return BigDecimal.ZERO;
        }
        return cpuSeconds.multiply(price.cpuHour()).add(gbSeconds.multiply(price.gbHour()))
                .divide(SECONDS_PER_HOUR, MathContext.DECIMAL64).setScale(6, RoundingMode.HALF_UP);
    }
}
