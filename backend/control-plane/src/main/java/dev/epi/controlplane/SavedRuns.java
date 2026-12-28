package dev.epi.controlplane;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** What is needed to continue a paused run in a new container: files in a directory, the rest in Postgres. */
@Component
class SavedRuns {

    /**
     * @param project the project as it was given to Epi. What to run and what to grant is always read
     *     from here, because the container could have changed the copy in the workspace
     * @param workspace the project as the steps left it
     * @param startCommit see {@link Changes}; null if the run keeps no branch
     */
    record SavedRun(
            Path project, Path workspace, Map<String, String> inputs, int nextStep, String startCommit, Duration remaining) {}

    private static final JsonMapper JSON = new JsonMapper();

    private final JdbcClient db;
    private final Path directory;

    SavedRuns(JdbcClient db, EpiProperties properties) throws IOException {
        this.db = db;
        this.directory = Files.createDirectories(properties.savedDirectory());
    }

    /** @param workspace this method takes over the file */
    void save(UUID run, Path project, Path workspace, Map<String, String> inputs, int nextStep, String startCommit,
            Duration remaining) throws IOException {
        if (!project.equals(projectOf(run))) {
            Files.copy(project, projectOf(run), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(workspace, workspaceOf(run), StandardCopyOption.REPLACE_EXISTING);
        db.sql("""
                insert into run_saved (run_id, inputs, next_step, start_commit, remaining_seconds)
                values (:run, :inputs, :step, :commit, :remaining)
                on conflict (run_id) do update set next_step = excluded.next_step,
                       remaining_seconds = excluded.remaining_seconds, saved_at = now()
                """)
                .param("run", run)
                .param("inputs", JSON.writeValueAsString(inputs))
                .param("step", nextStep)
                .param("commit", startCommit, java.sql.Types.VARCHAR)
                .param("remaining", Math.max(1, remaining.toSeconds()))
                .update();
    }

    boolean exists(UUID run) {
        return db.sql("select exists (select from run_saved where run_id = ?)").param(run).query(Boolean.class).single();
    }

    SavedRun load(UUID run) {
        return db.sql("select inputs, next_step, start_commit, remaining_seconds from run_saved where run_id = ?")
                .param(run)
                .query((row, n) -> new SavedRun(projectOf(run), workspaceOf(run),
                        JSON.readValue(row.getString("inputs"), new TypeReference<Map<String, String>>() {}),
                        row.getInt("next_step"), row.getString("start_commit"),
                        Duration.ofSeconds(row.getLong("remaining_seconds"))))
                .single();
    }

    /** The run goes on, so nobody may continue it from the saved state any more. Its project stays for the next pause. */
    void forget(UUID run) {
        db.sql("delete from run_saved where run_id = ?").param(run).update();
    }

    /** Does nothing if the run was never saved. */
    void delete(UUID run) {
        forget(run);
        try {
            Files.deleteIfExists(projectOf(run));
            Files.deleteIfExists(workspaceOf(run));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path projectOf(UUID run) {
        return directory.resolve(run + "-project.tar.gz");
    }

    private Path workspaceOf(UUID run) {
        return directory.resolve(run + "-workspace.tar.gz");
    }
}
