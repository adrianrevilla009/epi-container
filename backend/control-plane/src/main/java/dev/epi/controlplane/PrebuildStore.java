package dev.epi.controlplane;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Prebuilt project folders: what each was made from in Postgres, and the folders as files. */
@Repository
class PrebuildStore {

    private static final Logger log = LoggerFactory.getLogger(PrebuildStore.class);
    private static final String PREFIX = "prebuilt-";

    /** EXPIRED was ready, and is too old to be used. */
    enum State { BUILDING, READY, FAILED, EXPIRED }

    /**
     * @param gitCommit null if the repository could not be read
     * @param runId null if it could not start
     */
    record Prebuild(UUID id, String configuration, String url, String branch, String runner, boolean root, List<String> tools,
            String gitCommit, Instant at, UUID runId, State state, String problem) {

        boolean isFrom(MachineSettings settings) {
            return url.equals(settings.url()) && branch.equals(settings.branch()) && runner.equals(settings.runner())
                    && root == settings.root() && tools.equals(settings.tools());
        }

        boolean isFrom(MachineSettings settings, String commit) {
            return isFrom(settings) && Objects.equals(gitCommit, commit);
        }

        boolean isYoungerThan(Duration age) {
            return at.isAfter(Instant.now().minus(age));
        }
    }

    private final JdbcClient db;
    private final Path directory;
    private final Duration maxAge;

    PrebuildStore(JdbcClient db, EpiProperties properties, @Value("${epi.prebuilds.max-age}") Duration maxAge)
            throws IOException {
        this.db = db;
        this.directory = Files.createDirectories(properties.savedDirectory());
        this.maxAge = maxAge;
    }

    /** How a prebuild that is not ready stands follows from its run, so it is also right after a crash. */
    private JdbcClient.StatementSpec select(String where) {
        return db.sql("""
                select prebuilds.id, configuration, url, prebuilds.branch, prebuilds.runner, root, tools, prebuilds.git_commit, at,
                       run_id,
                       coalesce(problem, reason) as problem,
                       case when ready and at > :oldest then 'READY'
                            when ready then 'EXPIRED'
                            when problem is not null or state = 'DESTROYED' then 'FAILED'
                            else 'BUILDING' end as state
                  from prebuilds left join runs on runs.id = run_id
                """ + where)
                .param("oldest", Instant.now().minus(maxAge).atOffset(ZoneOffset.UTC));
    }

    /** @return the newest first */
    List<Prebuild> of(String configuration) {
        return select(" where configuration = :name order by at desc").param("name", configuration).query(Prebuild.class).list();
    }

    List<Prebuild> all() {
        return select(" order by at desc").query(Prebuild.class).list();
    }

    /** Whether a configuration asks for prebuilt folders like this one. */
    boolean isWanted(MachineSettings settings) {
        return db.sql("""
                select exists (select from configurations
                 where prebuild and url = ? and branch = ? and runner = ? and root = ? and tools = ?)
                """)
                .params(settings.url(), settings.branch(), settings.runner(), settings.root(),
                        String.join(",", settings.tools()))
                .query(Boolean.class).single();
    }

    void begin(UUID id, String configuration, MachineSettings settings, String commit) {
        db.sql("insert into prebuilds (id, configuration, url, branch, runner, root, tools, git_commit)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, configuration, settings.url(), settings.branch(), settings.runner(), settings.root(),
                        String.join(",", settings.tools()), commit)
                .update();
    }

    void setRun(UUID id, UUID run) {
        db.sql("update prebuilds set run_id = ? where id = ?").params(run, id).update();
    }

    /** Only the newest failure of a configuration is kept. */
    void failed(String configuration, MachineSettings settings, String commit, String problem) {
        forgetFailed(configuration);
        db.sql("""
                insert into prebuilds (id, configuration, url, branch, runner, root, tools, git_commit, problem)
                values (:id, :name, :url, :branch, :runner, :root, :tools, :commit, :problem)
                """)
                .param("id", UUID.randomUUID()).param("name", configuration).param("url", settings.url())
                .param("branch", settings.branch()).param("runner", settings.runner()).param("root", settings.root())
                .param("tools", String.join(",", settings.tools()))
                .param("commit", commit, java.sql.Types.VARCHAR).param("problem", problem)
                .update();
    }

    void forgetFailed(String configuration) {
        of(configuration).stream().filter(each -> each.state() == State.FAILED).forEach(each -> delete(each.id()));
    }

    void delete(UUID id) {
        db.sql("delete from prebuilds where id = ?").param(id).update();
        deleteFile(fileOf(id));
    }

    /** Stores the finished folder, which replaces all others of its configuration, unless it is no longer wanted. */
    void keep(UUID id, WorkspaceStore.Save save) throws IOException {
        Path part = Files.createTempFile(directory, PREFIX, ".part");
        try {
            save.to(part);
            Files.move(part, fileOf(id), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
        if (db.sql("update prebuilds set ready = true where id = ?").param(id).update() == 0) {
            deleteFile(fileOf(id));
            return;
        }
        db.sql("""
                select id from prebuilds where id <> :id
                   and configuration = (select configuration from prebuilds where id = :id)
                """).param("id", id).query(UUID.class).list().forEach(this::delete);
    }

    /** @param file belongs to the caller, who deletes it */
    record Taken(Prebuild prebuild, Path file) {}

    /** @return a folder made from exactly this commit and these settings, if there is one that is not too old */
    Optional<Taken> take(MachineSettings settings, String commit) {
        Prebuild found = all().stream().filter(each -> each.state() == State.READY && each.isFrom(settings, commit))
                .findFirst().orElse(null);
        if (found == null) {
            return Optional.empty();
        }
        // A second name for the file, so that it stays readable if a newer one replaces it now.
        Path name = directory.resolve(PREFIX + UUID.randomUUID() + ".part");
        try {
            try {
                Files.createLink(name, fileOf(found.id()));
            } catch (NoSuchFileException e) {
                throw e;
            } catch (FileSystemException | UnsupportedOperationException noLinksHere) {
                Files.copy(fileOf(found.id()), name);
            }
            return Optional.of(new Taken(found, name));
        } catch (IOException e) {
            log.warn("The prebuilt folder {} can't be used", found.id(), e);
            deleteFile(name);
            return Optional.empty();
        }
    }

    /** After a start: nothing is being built or used, whatever was going on before. */
    void cleanUp() throws IOException {
        db.sql("delete from prebuilds where not ready").update();
        Set<Path> wanted = new HashSet<>();
        all().forEach(each -> wanted.add(fileOf(each.id())));
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(file -> file.getFileName().toString().startsWith(PREFIX) && !wanted.contains(file))
                    .forEach(PrebuildStore::deleteFile);
        }
    }

    private Path fileOf(UUID id) {
        return directory.resolve(PREFIX + id + ".tar.gz");
    }

    private static void deleteFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
