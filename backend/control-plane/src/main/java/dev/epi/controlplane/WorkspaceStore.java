package dev.epi.controlplane;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Workspaces in Postgres, and their project folders as they were last stopped, as files. */
@Repository
class WorkspaceStore {

    private final JdbcClient db;
    private final Path directory;

    WorkspaceStore(JdbcClient db, EpiProperties properties) throws IOException {
        this.db = db;
        this.directory = Files.createDirectories(properties.savedDirectory());
    }

    void create(Workspace workspace) {
        db.sql("insert into workspaces (id, name, url, branch, runner, idle_seconds, root, model, skills, tools)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(workspace.id(), workspace.name(), workspace.url(), workspace.branch(), workspace.runner(),
                        workspace.idleSeconds(), workspace.root(), workspace.model(), String.join(",", workspace.skills()),
                        String.join(",", workspace.tools()))
                .update();
    }

    void change(UUID id, MachineSettings settings) {
        db.sql("update workspaces set branch = ?, runner = ?, idle_seconds = ?, root = ?, model = ?, skills = ?, tools = ?"
                + " where id = ?")
                .params(settings.branch(), settings.runner(), settings.idleSeconds(), settings.root(), settings.model(),
                        String.join(",", settings.skills()), String.join(",", settings.tools()), id)
                .update();
    }

    List<Workspace> all() {
        return db.sql("select * from workspaces order by name").query(Workspace.class).list();
    }

    Optional<Workspace> find(String name) {
        return db.sql("select * from workspaces where name = ?").param(name).query(Workspace.class).optional();
    }

    Optional<Workspace> find(UUID id) {
        return db.sql("select * from workspaces where id = ?").param(id).query(Workspace.class).optional();
    }

    void delete(UUID id) {
        db.sql("delete from workspaces where id = ?").param(id).update();
        try {
            Files.deleteIfExists(fileOf(id));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return the project folder as it was last saved */
    Optional<Path> saved(UUID id) {
        return Optional.of(fileOf(id)).filter(Files::exists);
    }

    /** Replaces the saved project folder, all or nothing. */
    void save(UUID id, Save save) throws IOException {
        Path file = Files.createTempFile(directory, "workspace-", ".part");
        try {
            save.to(file);
            Files.move(file, fileOf(id), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    interface Save {
        void to(Path file) throws IOException;
    }

    private Path fileOf(UUID id) {
        return directory.resolve("workspace-" + id + ".tar.gz");
    }
}
