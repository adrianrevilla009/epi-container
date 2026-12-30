package dev.epi.controlplane;

import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Counts what AI requests use, and offers the counts to a monitoring system such as Prometheus. */
@RestController
@EnableConfigurationProperties(AiPrices.class)
class Telemetry {

    /** In milliseconds. */
    private static final String SECONDS_STEPS = "{5,10,25,50,100,250,500,1000,2500,5000,10000,30000,60000,120000,300000,600000}";

    private final JdbcClient db;
    private final AiPrices prices;
    private final Health health;

    Telemetry(JdbcClient db, AiPrices prices, Health health) {
        this.health = health;
        this.db = db;
        this.prices = prices;
    }

    @Transactional
    void record(UUID run, String model, boolean own, AiPrices.Tokens tokens) {
        var dollars = own ? java.math.BigDecimal.ZERO : prices.cost(model, tokens);
        db.sql("""
                insert into ai_usage (run_id, model, input_tokens, output_tokens, cache_write, cache_write_hour,
                                      cache_read, dollars)
                select :run, :model, :input, :output, :write, :writeHour, :read, :dollars
                 where exists (select from runs where id = :run)
                """)
                .param("run", run)
                .param("model", model.length() > 100 ? model.substring(0, 100) : model)
                .param("input", tokens.input())
                .param("output", tokens.output())
                .param("write", tokens.cacheWrite())
                .param("writeHour", tokens.cacheWriteHour())
                .param("read", tokens.cacheRead())
                .param("dollars", dollars)
                .update();
        db.sql("update runs set ai_cost = ai_cost + ? where id = ?").params(dollars, run).update();
    }

    /** In Prometheus's text format. All of it counts from the start of the database. */
    @GetMapping(path = "/v1/metrics", produces = "text/plain; version=0.0.4")
    String metrics() {
        var text = new StringBuilder();
        metric(text, "epi_runs", "gauge", "Runs and workspace starts, by where and state", """
                select 'runner="' || runner || '",state="' || state || '"', count(*) from runs group by runner, state
                """);
        metric(text, "epi_ai_requests_total", "counter", "AI requests that were answered with a count of tokens", """
                select 'model="' || translate(model, '"\\', '__') || '"', count(*) from ai_usage group by model
                """);
        metric(text, "epi_ai_tokens_total", "counter", "Tokens, by model and kind", """
                select 'model="' || translate(model, '"\\', '__') || '",kind="' || kind || '"', sum(tokens)
                  from ai_usage,
                       lateral (values ('input', input_tokens), ('output', output_tokens),
                                       ('cache_write', cache_write + cache_write_hour), ('cache_read', cache_read))
                               as counted (kind, tokens)
                 group by model, kind
                """);
        metric(text, "epi_ai_cost_dollars_total", "counter", "Estimated cost of AI requests in US dollars", """
                select 'model="' || translate(model, '"\\', '__') || '"', sum(dollars) from ai_usage group by model
                """);
        metric(text, "epi_gateway_connections_total", "counter", "Connections that containers asked for", """
                select 'allowed="' || allowed || '"', sum(times) from run_audit where kind = 'HOST' group by allowed
                """);
        metric(text, "epi_hidden_values_total", "counter", "AI requests in which a kind of value was hidden", """
                select '', coalesce(sum(times), 0) from run_audit where kind = 'HIDDEN'
                """);
        metric(text, "epi_prompt_warnings_total", "counter", "AI requests with a sign of a prompt injection", """
                select '', coalesce(sum(times), 0) from run_audit where kind = 'WARNING'
                """);
        metric(text, "epi_runs_ended_total", "counter", "Runs and workspace starts that are over, by outcome", """
                select 'outcome="' || outcome || '"', count(*) from runs where state = 'DESTROYED' group by outcome
                """);
        metric(text, "epi_starts_total", "counter", "Runs and workspace starts that got to work", """
                select '', count(distinct run_id) from run_events where to_state = 'RUNNING'
                """);
        metric(text, "epi_start_seconds_total", "counter", "How long all of these took to get there, together", """
                select '', coalesce(sum(extract(epoch from at - created_at)), 0)
                  from (select run_id, min(at) as at from run_events where to_state = 'RUNNING' group by run_id) as starts
                  join runs on id = run_id
                """);
        metric(text, "epi_outages", "gauge", "How often a part did not work in the last 90 days", """
                select 'part="' || part || '"', count(*) from outages group by part
                """);
        // A container can ask for any name, so only those have one here that ever answered.
        metric(text, "epi_ai_results_total", "counter", "AI requests, by who ended them: ANSWERED, PROVIDER, EPI or CALLER", """
                select 'model="' || translate(model, '"\\\n', '___') || '",result="' || coalesce(failed_by, 'ANSWERED') || '"', count(*)
                  from (select failed_by, case when bool_or(failed_by is null) over (partition by model) then model else '(others)' end as model
                          from ai_requests) as named
                 group by model, coalesce(failed_by, 'ANSWERED')
                """);
        histogram(text, "epi_ai_overhead_seconds", "Epi's own work before an AI request goes out", "epi_ms");
        histogram(text, "epi_ai_first_seconds", "Time to the first piece of the AI's answer", "first_ms");
        histogram(text, "epi_ai_answer_seconds", "Time to the end of the AI's answer", "answer_ms");
        metric(text, "epi_gateway_results_total", "counter", "Connections of containers: OPENED, BLOCKED or FAILED", """
                select 'result="' || outcome || '"', sum(times) from connections group by outcome
                """);
        for (String[] each : new String[][] {{"cpu", "cpu_cores", "CPUs in use"}, {"memory_bytes", "memory_bytes", "Memory in use"},
                {"memory_limit_bytes", "memory_limit_bytes", "Memory that it may use"}, {"disk_bytes", "disk_bytes", "Used of the disk"},
                {"disk_total_bytes", "disk_size_bytes", "Size of the disk"}}) {
            metric(text, "epi_container_" + each[1], "gauge", each[2] + ", by container", """
                    select distinct on (run_id) 'run="' || run_id || '",project="' || translate(project, '"\\\n', '___') || '"', u.COLUMN
                      from machine_usage u join runs r on r.id = run_id
                     where at > now() - interval '2 minutes' and u.COLUMN is not null and state <> 'DESTROYED'
                     order by run_id, at desc
                    """.replace("COLUMN", each[0]));
        }
        text.append("# HELP epi_part_up Whether a part of Epi works\n# TYPE epi_part_up gauge\n");
        health.report().parts().forEach(part -> text.append("epi_part_up{part=\"").append(part.name()).append("\"} ")
                .append(part.problem() == null ? 1 : 0).append('\n'));
        return text.toString();
    }

    /** @param column milliseconds of the messages that got an answer */
    private void histogram(StringBuilder text, String name, String help, String column) {
        text.append("# HELP ").append(name).append(' ').append(help).append("\n# TYPE ").append(name).append(" histogram\n");
        db.sql("""
                with counted as (
                    select (select min(step) from unnest(:steps::bigint[]) as step where COLUMN <= step) as step, count(*) as times,
                           sum(COLUMN) as total
                      from ai_requests where message and failed_by is null and COLUMN is not null group by 1
                )
                select step, coalesce((select sum(times) from counted where counted.step <= steps.step), 0) as times
                  from unnest(:steps::bigint[]) as steps (step)
                union all select null, coalesce(sum(times), 0) from counted
                union all select -1, coalesce(sum(total), 0) from counted
                """.replace("COLUMN", column))
                .param("steps", SECONDS_STEPS)
                .query((row, n) -> {
                    long step = row.getLong("step");
                    boolean all = row.wasNull();
                    String value = row.getBigDecimal("times").toPlainString();
                    return all ? name + "_bucket{le=\"+Inf\"} " + value + "\n" + name + "_count " + value
                            : step < 0 ? name + "_sum " + row.getBigDecimal("times").movePointLeft(3).toPlainString()
                            : name + "_bucket{le=\"" + step / 1000.0 + "\"} " + value;
                })
                .list().forEach(line -> text.append(line).append('\n'));
    }

    private void metric(StringBuilder text, String name, String type, String help, String query) {
        text.append("# HELP ").append(name).append(' ').append(help).append('\n');
        text.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        List<String> lines = db.sql(query)
                .query((row, n) -> {
                    String labels = row.getString(1);
                    return name + (labels.isEmpty() ? "" : "{" + labels + "}") + " " + row.getBigDecimal(2).toPlainString();
                })
                .list();
        lines.forEach(line -> text.append(line).append('\n'));
    }
}
