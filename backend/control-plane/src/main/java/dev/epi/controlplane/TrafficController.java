package dev.epi.controlplane;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What went through the gateway: how much, how fast, what failed, and what was hidden or blocked. */
@RestController
class TrafficController {

    /** In milliseconds: half were at most as slow as this, then 95 and 99 of 100. */
    record Percentiles(double p50, double p95, double p99) {}

    /**
     * AI requests.
     *
     * @param failed by the provider's fault, or that of one of the person's own models
     * @param refused by Epi
     * @param stopped by the program that asked
     * @param first from the time that a message left Epi to the first piece of its answer; null if there was none
     * @param answer the same to its end
     * @param epi what Epi itself needed before it went out
     * @param tokensPerSecond the median, once the answer has begun; null if there was none
     * @param hidden requests in which something was hidden
     * @param suspicious requests with a sign of a prompt injection
     */
    record Asked(long requests, long answered, long failed, long refused, long stopped, Percentiles first, Percentiles answer,
            Percentiles epi, Double tokensPerSecond, long hidden, long suspicious) {

        static final Asked NOTHING = new Asked(0, 0, 0, 0, 0, null, null, null, null, 0, 0);
    }

    record Connections(long opened, long blocked, long failed) {}

    /** An hour or a day. */
    record Slot(Instant from, Instant to, Asked ai, Connections network) {}

    record OfModel(String model, boolean own, Asked ai) {}

    /** @param by who ended the request */
    record Failure(Traffic.By by, String error, long times, Instant newest) {}

    /** @param values a value counts again in each request that has it */
    record Hidden(String kind, long requests, long values) {}

    /** @param p95 milliseconds to connect, at most; null if nothing was opened */
    record Host(String host, long opened, long blocked, long failed, String error, Integer p95) {}

    record View(Instant since, Asked ai, Connections network, Integer connectP95, List<Slot> slots, List<OfModel> models,
            List<Failure> failures, List<Hidden> hidden, List<Host> hosts) {}

    private static final String NUMBERS = """
            count(*) as requests, count(*) filter (where failed_by is null) as answered,
            count(*) filter (where failed_by = 'PROVIDER') as failed, count(*) filter (where failed_by = 'EPI') as refused,
            count(*) filter (where failed_by = 'CALLER') as stopped,
            percentile_cont(array[0.5, 0.95, 0.99]) within group (order by first_ms) filter (where message and failed_by is null) as first,
            percentile_cont(array[0.5, 0.95, 0.99]) within group (order by answer_ms) filter (where message and failed_by is null) as answer,
            percentile_cont(array[0.5, 0.95, 0.99]) within group (order by epi_ms) filter (where message and answer_ms is not null) as epi,
            percentile_cont(0.5) within group (order by output_tokens * 1000.0 / nullif(answer_ms - first_ms, 0))
                filter (where message and failed_by is null and output_tokens > 0 and answer_ms > first_ms) as speed,
            count(*) filter (where hidden <> '{}') as hidden, count(*) filter (where signs > 0) as suspicious
            """;
    private static final String AI = " from ai_requests where at >= :since and (:workspace::uuid is null"
            + " or run_id in (select id from runs where workspace_id = :workspace)) ";
    private static final String NETWORK = AI.replace("ai_requests where at", "connections where hour");

    private final JdbcClient db;
    private final Workspaces workspaces;

    TrafficController(JdbcClient db, Workspaces workspaces) {
        this.db = db;
        this.workspaces = workspaces;
    }

    /**
     * @param zone where a day begins for the person
     * @param workspace only what one workspace did, in all its starts; or null for everything
     */
    @GetMapping("/v1/traffic")
    View traffic(@RequestParam(defaultValue = "1") int days, @RequestParam(defaultValue = "UTC") String zone,
            @RequestParam(required = false) String workspace) {
        TimeSlots times = TimeSlots.last(days, zone);
        UUID id = workspace == null ? null : workspaces.id(workspace);

        Asked[] asked = new Asked[times.count()];
        Asked all = select("select date_trunc(:unit, at, :zone) as slot, " + NUMBERS + AI + "group by grouping sets ((slot), ())", times, id)
                .param("unit", unit(times)).param("zone", times.zone())
                .query((row, n) -> {
                    Asked numbers = asked(row);
                    var slot = row.getTimestamp("slot");
                    if (slot == null) {
                        return numbers;
                    }
                    put(asked, times, slot.toInstant(), numbers);
                    return null;
                })
                .list().stream().filter(Objects::nonNull).findFirst().orElse(Asked.NOTHING);

        Connections[] opened = new Connections[times.count()];
        Connections network = select("""
                select date_trunc(:unit, hour, :zone) as slot, coalesce(sum(times) filter (where outcome = 'OPENED'), 0) as opened,
                       coalesce(sum(times) filter (where outcome = 'BLOCKED'), 0) as blocked,
                       coalesce(sum(times) filter (where outcome = 'FAILED'), 0) as failed
                """ + NETWORK + "group by grouping sets ((slot), ())", times, id)
                .param("unit", unit(times)).param("zone", times.zone())
                .query((row, n) -> {
                    var numbers = new Connections(row.getLong("opened"), row.getLong("blocked"), row.getLong("failed"));
                    var slot = row.getTimestamp("slot");
                    if (slot == null) {
                        return numbers;
                    }
                    put(opened, times, slot.toInstant(), numbers);
                    return null;
                })
                .list().stream().filter(Objects::nonNull).findFirst().orElse(new Connections(0, 0, 0));

        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < times.count(); i++) {
            slots.add(new Slot(times.from(i), times.to(i), asked[i] == null ? Asked.NOTHING : asked[i],
                    opened[i] == null ? new Connections(0, 0, 0) : opened[i]));
        }

        List<OfModel> models = select("select model, own, " + NUMBERS + AI
                + "and message group by model, own order by requests desc limit 20", times, id)
                .query((row, n) -> new OfModel(row.getString("model"), row.getBoolean("own"), asked(row))).list();
        List<Failure> failures = select("select failed_by as by, error, count(*) as times, max(at) as newest" + AI
                + "and failed_by is not null group by failed_by, error order by times desc limit 20", times, id)
                .query(Failure.class).list();
        List<Hidden> hidden = select("select key as kind, count(*) as requests, sum(value::bigint) as values"
                + AI.replace("from ai_requests", "from ai_requests, jsonb_each_text(hidden)")
                + "group by key order by requests desc", times, id)
                .query(Hidden.class).list();
        return new View(times.from(0), all, network, connectP95(times, id), slots, models, failures, hidden, hosts(times, id));
    }

    /** Counts are stored for whole hours in UTC. Where a day begins at half past, it is some minutes off. */
    private List<Host> hosts(TimeSlots times, UUID workspace) {
        return select("""
                with counted as (select host, outcome, error, up_to_ms, times""" + NETWORK + """
                ), running as (
                    select host, up_to_ms, sum(sum(times)) over (partition by host order by up_to_ms) as so_far,
                           sum(sum(times)) over (partition by host) as total
                      from counted where outcome = 'OPENED' and up_to_ms > 0 group by host, up_to_ms
                )
                select host, coalesce(sum(times) filter (where outcome = 'OPENED'), 0) as opened,
                       coalesce(sum(times) filter (where outcome = 'BLOCKED'), 0) as blocked,
                       coalesce(sum(times) filter (where outcome = 'FAILED'), 0) as failed,
                       max(error) filter (where outcome = 'FAILED') as error,
                       (select min(up_to_ms) from running where running.host = counted.host and so_far >= 0.95 * total) as p95
                  from counted group by host order by sum(times) desc limit 20
                """, times, workspace).query(Host.class).list();
    }

    private Integer connectP95(TimeSlots times, UUID workspace) {
        return select("""
                with running as (
                    select up_to_ms, sum(sum(times)) over (order by up_to_ms) as so_far, sum(sum(times)) over () as total
                """ + NETWORK + """
                       and outcome = 'OPENED' and up_to_ms > 0 group by up_to_ms
                )
                select min(up_to_ms) as p95 from running where so_far >= 0.95 * total
                """, times, workspace).query((row, n) -> Optional.ofNullable(row.getObject("p95", Integer.class)))
                .single().orElse(null);
    }

    private JdbcClient.StatementSpec select(String query, TimeSlots times, UUID workspace) {
        return db.sql(query).param("since", times.since()).param("workspace", workspace, Types.OTHER);
    }

    private static String unit(TimeSlots times) {
        return times.unit() == ChronoUnit.HOURS ? "hour" : "day";
    }

    private static <T> void put(T[] slots, TimeSlots times, Instant from, T numbers) {
        int slot = times.of(from);
        if (slot >= 0) {
            slots[slot] = numbers;
        }
    }

    private static Asked asked(ResultSet row) throws SQLException {
        double speed = row.getDouble("speed");
        return new Asked(row.getLong("requests"), row.getLong("answered"), row.getLong("failed"), row.getLong("refused"),
                row.getLong("stopped"), percentiles(row.getArray("first")), percentiles(row.getArray("answer")),
                percentiles(row.getArray("epi")), speed == 0 ? null : (Double) speed, row.getLong("hidden"), row.getLong("suspicious"));
    }

    private static Percentiles percentiles(Array array) throws SQLException {
        if (array == null) {
            return null;
        }
        Double[] values = (Double[]) array.getArray();
        return new Percentiles(values[0], values[1], values[2]);
    }
}
