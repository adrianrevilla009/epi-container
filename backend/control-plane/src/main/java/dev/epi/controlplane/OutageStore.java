package dev.epi.controlplane;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** When parts of Epi did not work. */
@Repository
class OutageStore {

    /** Epi itself, when it was not running. */
    static final String EPI = "epi";

    private static final Duration KEEP = Duration.ofDays(90);

    /** @param endedAt null while it lasts */
    record Outage(String part, Instant startedAt, Instant endedAt, String problem) {}

    private record Looks(Instant checkedSince, Instant checkedAt) {}

    private final JdbcClient db;

    OutageStore(JdbcClient db) {
        this.db = db;
    }

    /**
     * Remembers that Epi looked at its parts now. If it did not for a while, it was not running.
     *
     * @param before when it last looked since it was started, or null. The database does not know if it was gone itself
     * @param patience the longest time between two looks that means nothing
     */
    @Transactional
    void lookedAt(Instant now, Instant before, Duration patience) {
        Instant stored = db.sql("select checked_since, checked_at from installation").query(Looks.class).single().checkedAt();
        Instant last = before != null && (stored == null || before.isAfter(stored)) ? before : stored;
        if (before == null && last != null) {
            // Nobody knows how these went on, and they begin again if they still last.
            db.sql("update outages set ended_at = greatest(started_at, ?) where ended_at is null").param(utc(last)).update();
        }
        if (last != null && last.plus(patience).isBefore(now)) {
            db.sql("insert into outages (part, started_at, ended_at, problem) values (?, ?, ?, 'Epi was not running')")
                    .params(EPI, utc(last), utc(now)).update();
        }
        db.sql("update installation set checked_at = :now, checked_since = coalesce(checked_since, :now)")
                .param("now", utc(now)).update();
        db.sql("delete from outages where ended_at < ?").param(utc(now.minus(KEEP))).update();
    }

    void begin(String part, Instant since, String problem) {
        db.sql("insert into outages (part, started_at, problem) values (?, ?, ?) on conflict (part) where ended_at is null do nothing")
                .params(part, utc(since), problem).update();
    }

    void end(String part, Instant at) {
        db.sql("update outages set ended_at = ? where part = ? and ended_at is null").params(utc(at), part).update();
    }

    /** @return the oldest first */
    List<Outage> since(Instant time) {
        return db.sql("select part, started_at, ended_at, problem from outages where ended_at is null or ended_at > ? order by started_at")
                .param(utc(time)).query(Outage.class).list();
    }

    /** @return when Epi began to look at its parts, or null */
    Instant checkedSince() {
        return db.sql("select checked_since, checked_at from installation").query(Looks.class).single().checkedSince();
    }

    private static java.time.OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }
}
