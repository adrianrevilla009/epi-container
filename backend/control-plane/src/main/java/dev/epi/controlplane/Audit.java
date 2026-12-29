package dev.epi.controlplane;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What each run was granted and what it tried to reach. Never holds a secret's value. */
@Component
class Audit {

    enum Kind { GRANT, HOST, AI, HIDDEN, WARNING }

    record Entry(Kind kind, String target, boolean allowed, long times, Instant firstAt, Instant lastAt) {}

    /** A container chooses the names it asks for, so without a limit it could fill the database. */
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_TARGET = 300;
    private static final String OTHERS = "(others)";

    private final JdbcClient db;

    Audit(JdbcClient db) {
        this.db = db;
    }

    void record(UUID run, Kind kind, String target, boolean allowed) {
        String name = target.length() > MAX_TARGET ? target.substring(0, MAX_TARGET) : target;
        db.sql("""
                insert into run_audit (run_id, kind, target, allowed)
                select :run, :kind,
                       case when (select count(*) from run_audit where run_id = :run) < :max
                              or exists (select from run_audit where run_id = :run and kind = :kind
                                                                 and target = :target and allowed = :allowed)
                            then :target else :others end,
                       :allowed
                on conflict (run_id, kind, target, allowed)
                do update set times = run_audit.times + 1, last_at = now()
                """)
                .param("run", run)
                .param("kind", kind.name())
                .param("target", name)
                .param("allowed", allowed)
                .param("max", MAX_ENTRIES)
                .param("others", OTHERS)
                .update();
    }

    List<Entry> of(UUID run) {
        return db.sql("select kind, target, allowed, times, first_at, last_at from run_audit where run_id = ? order by id")
                .param(run)
                .query(Entry.class)
                .list();
    }
}
