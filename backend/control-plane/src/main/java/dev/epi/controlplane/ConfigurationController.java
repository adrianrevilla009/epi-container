package dev.epi.controlplane;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Repositories that a person saved to choose from. A new workspace copies the settings, so later changes don't reach it. */
@RestController
class ConfigurationController {

    private final JdbcClient db;
    private final RunService runs;

    ConfigurationController(JdbcClient db, RunService runs) {
        this.db = db;
        this.runs = runs;
    }

    record Configuration(String name, String url, String branch, String runner, long idleSeconds, boolean root) {}

    @GetMapping("/v1/configurations")
    List<Configuration> all() {
        return db.sql("select * from configurations order by name").query(Configuration.class).list();
    }

    /** Adds or replaces it. */
    @PutMapping("/v1/configurations/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void put(@PathVariable String name, @RequestBody MachineSettings request) {
        MachineSettings settings = request.checked(runs.runners().keySet());
        db.sql("""
                insert into configurations (name, url, branch, runner, idle_seconds, root) values (?, ?, ?, ?, ?, ?)
                on conflict (name) do update set url = excluded.url, branch = excluded.branch, runner = excluded.runner,
                    idle_seconds = excluded.idle_seconds, root = excluded.root
                """)
                .params(MachineSettings.checkedName(name), settings.url(), settings.branch(), settings.runner(),
                        settings.idleSeconds(), settings.root())
                .update();
    }

    @DeleteMapping("/v1/configurations/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        if (db.sql("delete from configurations where name = ?").param(name).update() == 0) {
            throw new BadRequestException("There is no configuration '" + name + "'");
        }
    }
}
