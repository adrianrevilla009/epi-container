package dev.epi.controlplane;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Triggers in Postgres, and what each has dealt with. */
@Repository
public class TriggerStore {

    /** @param runState and {@code outcome} are those of its run, if there is one */
    record Item(String item, String state, String note, UUID runId, RunState runState, Outcome outcome, Instant at) {}

    private final JdbcClient db;

    TriggerStore(JdbcClient db) {
        this.db = db;
    }

    List<Trigger> all() {
        return db.sql("select * from triggers order by name").query(Trigger.class).list();
    }

    Optional<Trigger> find(String name) {
        return db.sql("select * from triggers where name = ?").param(name).query(Trigger.class).optional();
    }

    List<Trigger> due() {
        return db.sql("select * from triggers where not paused and next_at <= now() order by next_at").query(Trigger.class).list();
    }

    /**
     * Adds or replaces the one with this name. It stays paused if it was.
     *
     * @param known what is there already and must not start anything; null to keep what is known
     */
    @Transactional
    void save(Trigger trigger, Collection<String> known) {
        UUID id = db.sql("""
                insert into triggers (name, event, url, branch, workflow, runner, inputs, schedule, zone, label, next_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (name) do update set event = excluded.event, url = excluded.url, branch = excluded.branch,
                    workflow = excluded.workflow, runner = excluded.runner, inputs = excluded.inputs,
                    schedule = excluded.schedule, zone = excluded.zone, label = excluded.label, next_at = excluded.next_at,
                    problem = null
                returning id
                """)
                .params(trigger.name(), trigger.event().name(), trigger.url(), trigger.branch(), trigger.workflow(),
                        trigger.runner(), trigger.inputs(), trigger.schedule(), trigger.zone(), trigger.label(),
                        trigger.nextAt().atOffset(ZoneOffset.UTC))
                .query(UUID.class).single();
        if (known != null) {
            db.sql("delete from trigger_items where trigger_id = ?").param(id).update();
            addKnown(id, known);
        }
    }

    @Transactional
    void resume(UUID id, Instant nextAt, Collection<String> known) {
        addKnown(id, known);
        db.sql("update triggers set paused = false, problem = null, next_at = ? where id = ?")
                .params(nextAt.atOffset(ZoneOffset.UTC), id).update();
    }

    private void addKnown(UUID id, Collection<String> known) {
        for (String item : known) {
            db.sql("insert into trigger_items (trigger_id, item, state) values (?, ?, 'KNOWN') on conflict do nothing")
                    .params(id, item).update();
        }
    }

    void pause(UUID id) {
        db.sql("update triggers set paused = true where id = ?").param(id).update();
    }

    void delete(UUID id) {
        db.sql("delete from triggers where id = ?").param(id).update();
    }

    /** Does nothing if a person changed the trigger since it was read. */
    void setNext(Trigger read, Instant nextAt, String problem) {
        db.sql("update triggers set next_at = :next, problem = :problem where id = :id and next_at = :before")
                .param("next", nextAt.atOffset(ZoneOffset.UTC))
                .param("problem", problem, java.sql.Types.VARCHAR)
                .param("id", read.id())
                .param("before", read.nextAt().atOffset(ZoneOffset.UTC))
                .update();
    }

    boolean isKnown(UUID id, String item) {
        return db.sql("select exists (select from trigger_items where trigger_id = ? and item = ?)")
                .params(id, item).query(Boolean.class).single();
    }

    /**
     * Before the run, so that a crash can lose a start but never repeat it.
     *
     * @return whether it is this caller's to start
     */
    boolean claim(UUID id, String item) {
        return db.sql("insert into trigger_items (trigger_id, item, state) values (?, ?, 'STARTING') on conflict do nothing")
                .params(id, item).update() == 1;
    }

    /** For a person, who may start the same thing again. */
    void claimAgain(UUID id, String item) {
        db.sql("""
                insert into trigger_items (trigger_id, item, state) values (?, ?, 'STARTING')
                on conflict (trigger_id, item) do update set state = 'STARTING', note = null, run_id = null, at = now()
                """).params(id, item).update();
    }

    /** Then it counts as new again. */
    void forget(UUID id, String item) {
        db.sql("delete from trigger_items where trigger_id = ? and item = ?").params(id, item).update();
    }

    void started(UUID id, String item, UUID run) {
        db.sql("update trigger_items set state = 'STARTED', run_id = ? where trigger_id = ? and item = ?")
                .params(run, id, item).update();
    }

    void failed(UUID id, String item, String why) {
        db.sql("update trigger_items set state = 'FAILED', note = ? where trigger_id = ? and item = ?")
                .params(why, id, item).update();
    }

    void skipped(UUID id, String item, String why) {
        db.sql("insert into trigger_items (trigger_id, item, state, note) values (?, ?, 'SKIPPED', ?) on conflict do nothing")
                .params(id, item, why).update();
    }

    int startsToday(UUID id) {
        return db.sql("select count(*) from trigger_items where trigger_id = ? and state in ('STARTED', 'FAILED')"
                + " and at > now() - interval '1 day'").param(id).query(Integer.class).single();
    }

    boolean hasUnfinishedRun(UUID id) {
        return db.sql("select exists (select from trigger_items join runs on runs.id = run_id"
                + " where trigger_id = ? and runs.state <> 'DESTROYED')").param(id).query(Boolean.class).single();
    }

    /** After a crash nobody knows how far these came. */
    void failInterrupted() {
        db.sql("update trigger_items set state = 'FAILED', note = 'Epi stopped before it could start' where state = 'STARTING'")
                .update();
    }

    /** @return the newest first, without what was there before the trigger */
    List<Item> newest(UUID id) {
        return db.sql("""
                select item, trigger_items.state, note, run_id, runs.state as run_state, outcome, at
                  from trigger_items left join runs on runs.id = run_id
                 where trigger_id = ? and trigger_items.state <> 'KNOWN' order by at desc limit 5
                """).param(id).query(Item.class).list();
    }
}
