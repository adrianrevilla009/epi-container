package dev.epi.controlplane;

import dev.epi.schema.EpiConfig;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Runs, their history, logs and results in Postgres. */
@Repository
public class RunStore {

    public enum LogStream { EPI, STDOUT, STDERR }

    public record LogEntry(long id, LogStream stream, byte[] data) {}

    public record Event(Instant at, RunState fromState, RunState toState, String reason) {}

    private final JdbcClient db;

    public RunStore(JdbcClient db) {
        this.db = db;
    }

    public UUID installationId() {
        return db.sql("select id from installation").query(UUID.class).single();
    }

    /** @param branch can be null, like {@code origin} */
    @Transactional
    public Run create(UUID id, String project, String source, String workflow, String runner, String branch,
            EpiConfig.Resources resources, RunService.Origin origin) {
        db.sql("""
                insert into runs (id, project, source, workflow, runner, branch, cpu, memory_bytes, git_url, git_commit, state)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'REQUESTED')
                """)
                .params(Arrays.asList(id, project, source, workflow, runner, branch, resources.cpu(), resources.memoryBytes(),
                        origin == null ? null : origin.url(), origin == null ? null : origin.commit()))
                .update();
        addEvent(id, null, RunState.REQUESTED, null);
        return find(id).orElseThrow();
    }

    public void setWorkspace(UUID id, UUID workspace) {
        db.sql("update runs set workspace_id = ? where id = ?").params(workspace, id).update();
    }

    /** @param cause what started it, if it was not a person */
    public void setCause(UUID id, String cause) {
        db.sql("update runs set cause = ? where id = ?").params(cause, id).update();
    }

    /** @return the newest run of a workspace */
    public Optional<Run> newestOf(UUID workspace) {
        return db.sql("select * from runs where workspace_id = ? order by created_at desc limit 1")
                .param(workspace)
                .query(Run.class)
                .optional();
    }

    public Optional<Run> find(UUID id) {
        return db.sql("select * from runs where id = ?").param(id).query(Run.class).optional();
    }

    public List<Run> newest(int limit) {
        return db.sql("select * from runs order by created_at desc limit ?").param(limit).query(Run.class).list();
    }

    /** Runs that should have a thread. Saved ones don't. */
    public List<Run> unfinished() {
        return db.sql("select * from runs where state not in ('SAVED', 'DESTROYED')").query(Run.class).list();
    }

    /** @return saved runs that nobody continued since then */
    public List<UUID> savedBefore(Instant time) {
        return db.sql("select id from runs join run_saved on run_id = id where state = 'SAVED' and saved_at < ?")
                .param(time.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .list();
    }

    /**
     * Moves a run to its next state and records the change.
     *
     * @throws IllegalStateException if the run can't go from its current state to {@code next}
     */
    @Transactional
    public void transition(UUID id, RunState next, String reason) {
        RunState current = db.sql("select state from runs where id = ? for update")
                .param(id)
                .query(RunState.class)
                .single();
        if (!current.canBecome(next)) {
            throw new IllegalStateException("Run " + id + " can't go from " + current + " to " + next);
        }
        // Reaching DESTROYED without an outcome means that nobody could finish the work.
        db.sql("""
                update runs
                   set state = :next,
                       reason = coalesce(reason, :reason),
                       outcome = case when :next in ('FAILED', 'DESTROYED') then coalesce(outcome, 'FAILED') else outcome end,
                       finished_at = case when :next = 'DESTROYED' then now() end
                 where id = :id
                """)
                .param("next", next.name())
                .param("reason", reason, java.sql.Types.VARCHAR)
                .param("id", id)
                .update();
        addEvent(id, current, next, reason);
    }

    /** Records how the work ended. The first outcome stands. */
    public void setOutcome(UUID id, Outcome outcome, String reason) {
        db.sql("update runs set outcome = :outcome, reason = :reason where id = :id and outcome is null")
                .param("outcome", outcome.name())
                .param("reason", reason, java.sql.Types.VARCHAR)
                .param("id", id)
                .update();
    }

    /** @param waitingFor null if the run no longer waits */
    public void setWaitingFor(UUID id, String waitingFor) {
        db.sql("update runs set waiting_for = :text where id = :id")
                .param("text", waitingFor, java.sql.Types.VARCHAR)
                .param("id", id)
                .update();
    }

    public void setPushed(UUID id) {
        db.sql("update runs set pushed = true where id = ?").param(id).update();
    }

    public void setExpiry(UUID id, Instant expiresAt) {
        db.sql("update runs set expires_at = ? where id = ?").params(expiresAt.atOffset(ZoneOffset.UTC), id).update();
    }

    private void addEvent(UUID id, RunState from, RunState to, String reason) {
        db.sql("insert into run_events (run_id, from_state, to_state, reason) values (:id, :from, :to, :reason)")
                .param("id", id)
                .param("from", from == null ? null : from.name(), java.sql.Types.VARCHAR)
                .param("to", to.name())
                .param("reason", reason, java.sql.Types.VARCHAR)
                .update();
    }

    public List<Event> events(UUID id) {
        return db.sql("select at, from_state, to_state, reason from run_events where run_id = ? order by id")
                .param(id)
                .query(Event.class)
                .list();
    }

    public void addLog(UUID id, LogStream stream, byte[] data) {
        db.sql("insert into run_logs (run_id, stream, data) values (?, ?, ?)")
                .params(id, stream.name(), data)
                .update();
    }

    public List<LogEntry> logs(UUID id, long after, int limit) {
        return db.sql("select id, stream, data from run_logs where run_id = ? and id > ? order by id limit ?")
                .params(id, after, limit)
                .query((row, n) -> new LogEntry(
                        row.getLong("id"), LogStream.valueOf(row.getString("stream")), row.getBytes("data")))
                .list();
    }

    /** Replaces what an earlier pause saved. Either can be null. */
    public void saveResults(UUID id, byte[] archive, byte[] patch) {
        db.sql("insert into run_results (run_id, archive, patch) values (:id, :archive, :patch)"
                + " on conflict (run_id) do update set archive = excluded.archive, patch = excluded.patch")
                .param("id", id)
                .param("archive", archive, java.sql.Types.BINARY)
                .param("patch", patch, java.sql.Types.BINARY)
                .update();
    }

    public Optional<byte[]> results(UUID id) {
        return result(id, "archive");
    }

    public Optional<byte[]> patch(UUID id) {
        return result(id, "patch");
    }

    private Optional<byte[]> result(UUID id, String column) {
        return db.sql("select " + column + " from run_results where run_id = ? and " + column + " is not null")
                .param(id)
                .query((row, n) -> row.getBytes(1))
                .optional();
    }
}
