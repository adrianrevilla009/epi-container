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

    private final JdbcClient db;
    private final AiPrices prices;

    Telemetry(JdbcClient db, AiPrices prices) {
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
        return text.toString();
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
