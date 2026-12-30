package dev.epi.controlplane;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** How Epi is, and how it was. */
@RestController
class HealthController {

    /**
     * An hour or a day.
     *
     * @param startSeconds how long the runs that began to work in it took to get there, in the middle; null if there were none
     * @param atOnce how many containers existed at the same time, at most
     */
    record Slot(Instant from, Instant to, long succeeded, long failed, long cancelled, Double startSeconds, int atOnce) {}

    record Failure(UUID run, String project, String workflow, String reason, Instant at) {}

    /**
     * @param since where the slots begin
     * @param checkedSince when Epi began to look at its parts, which can be later, or null
     */
    record History(Instant since, Instant checkedSince, List<Slot> slots, Double startSeconds, List<OutageStore.Outage> outages,
            List<Failure> failures) {}

    private record Ended(Instant at, Outcome outcome) {}

    private record Started(Instant at, double seconds) {}

    record Span(Instant start, Instant finish) {}

    private final Health health;
    private final OutageStore outages;
    private final JdbcClient db;

    HealthController(Health health, OutageStore outages, JdbcClient db) {
        this.health = health;
        this.outages = outages;
        this.db = db;
    }

    /** Works without the database too, for whoever has the backend's token. */
    @GetMapping("/v1/health")
    Health.Report now() {
        return health.report();
    }

    /** @param zone where a day begins for the person */
    @GetMapping("/v1/health/history")
    History history(@RequestParam(defaultValue = "1") int days, @RequestParam(defaultValue = "UTC") String zone) {
        if (days < 1 || days > 90) {
            throw new BadRequestException("'days' is between 1 and 90");
        }
        ChronoUnit unit = days == 1 ? ChronoUnit.HOURS : ChronoUnit.DAYS;
        ZonedDateTime current;
        try {
            current = ZonedDateTime.now(ZoneId.of(zone)).truncatedTo(unit);
        } catch (DateTimeException e) {
            throw new BadRequestException("There is no time zone '" + zone + "'");
        }
        int count = days == 1 ? 24 : days;
        List<Instant> limits = new ArrayList<>();
        for (int i = count - 1; i >= -1; i--) {
            limits.add(current.minus(i, unit).toInstant());
        }
        Instant since = limits.getFirst();
        var from = since.atOffset(ZoneOffset.UTC);

        List<Ended> ended = db.sql("select finished_at as at, outcome from runs where finished_at >= ?").param(from)
                .query(Ended.class).list();
        // Only the first time: a paused run that goes on in another container starts again.
        List<Started> started = db.sql("""
                select min(at) as at, extract(epoch from min(at) - created_at)::float8 as seconds
                  from run_events join runs on runs.id = run_id
                 where to_state = 'RUNNING' group by runs.id having min(at) >= ?
                """).param(from).query(Started.class).list();
        List<Span> spans = db.sql("""
                with changes as (
                    select to_state, at as start, coalesce(lead(at) over (partition by run_id order by id), now()) as finish
                      from run_events
                     where run_id in (select id from runs where finished_at is null or finished_at >= ?)
                )
                select start, finish from changes
                 where to_state in ('PROVISIONING', 'PREPARING', 'RUNNING', 'PAUSED', 'COLLECTING') and finish > ? and finish > start
                """).params(from, from).query(Span.class).list();

        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Instant start = limits.get(i);
            Instant end = limits.get(i + 1);
            slots.add(new Slot(start, end, count(ended, Outcome.SUCCEEDED, start, end), count(ended, Outcome.FAILED, start, end),
                    count(ended, Outcome.CANCELLED, start, end),
                    middle(started.stream().filter(each -> isIn(each.at(), start, end)).toList()), atOnce(spans, start, end)));
        }
        List<Failure> failures = db.sql("""
                select id as run, project, workflow, reason, finished_at as at from runs
                 where finished_at >= ? and outcome = 'FAILED' order by finished_at desc limit 10
                """).param(from).query(Failure.class).list();
        return new History(since, outages.checkedSince(), slots, middle(started), outages.since(since), failures);
    }

    private static boolean isIn(Instant time, Instant start, Instant end) {
        return !time.isBefore(start) && time.isBefore(end);
    }

    private static long count(List<Ended> ended, Outcome outcome, Instant start, Instant end) {
        return ended.stream().filter(each -> each.outcome() == outcome && isIn(each.at(), start, end)).count();
    }

    private static Double middle(List<Started> started) {
        double[] sorted = started.stream().mapToDouble(Started::seconds).sorted().toArray();
        int half = sorted.length / 2;
        return sorted.length == 0 ? null : sorted.length % 2 == 1 ? sorted[half] : (Double) ((sorted[half - 1] + sorted[half]) / 2);
    }

    static int atOnce(List<Span> spans, Instant start, Instant end) {
        record Change(Instant at, int by) {}
        List<Change> changes = new ArrayList<>();
        for (Span span : spans) {
            if (span.start().isBefore(end) && span.finish().isAfter(start)) {
                changes.add(new Change(span.start().isBefore(start) ? start : span.start(), 1));
                changes.add(new Change(span.finish(), -1));
            }
        }
        // A run's states follow each other, so an end comes before a start at the same time.
        changes.sort(Comparator.comparing(Change::at).thenComparing(Change::by));
        int now = 0;
        int most = 0;
        for (Change change : changes) {
            now += change.by();
            most = Math.max(most, now);
        }
        return most;
    }
}
