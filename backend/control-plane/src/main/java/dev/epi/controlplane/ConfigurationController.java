package dev.epi.controlplane;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Repositories that a person saved to choose from. A new workspace copies the settings, so later changes don't reach it. */
@RestController
class ConfigurationController {

    private final JdbcClient db;
    private final RunService runs;
    private final Workspaces workspaces;
    private final Models models;
    private final Skills skills;
    private final Tools tools;
    private final Prebuilds prebuilds;
    private final PrebuildStore prebuildStore;

    ConfigurationController(JdbcClient db, RunService runs, Workspaces workspaces, Models models, Skills skills,
            Tools tools, Prebuilds prebuilds, PrebuildStore prebuildStore) {
        this.db = db;
        this.runs = runs;
        this.workspaces = workspaces;
        this.models = models;
        this.skills = skills;
        this.tools = tools;
        this.prebuilds = prebuilds;
        this.prebuildStore = prebuildStore;
    }

    record Configuration(String name, String url, String branch, String runner, long idleSeconds, boolean root, String model,
            List<String> skills, List<String> tools, boolean prebuild) {}

    /** @param prebuilds the newest first: the one that is ready or expired, and one that is being built or failed */
    record View(@JsonUnwrapped Configuration configuration, List<PrebuildStore.Prebuild> prebuilds) {}

    /** @param prebuild whether a project folder is kept ready for new workspaces. Null for no */
    record NewConfiguration(String url, String branch, String runner, Long idleSeconds, Boolean root, String model,
            List<String> skills, List<String> tools, Boolean prebuild) {}

    @GetMapping("/v1/configurations")
    List<View> all() {
        List<PrebuildStore.Prebuild> all = prebuildStore.all();
        return db.sql("select * from configurations order by name").query(Configuration.class).list().stream()
                .map(each -> new View(each, all.stream().filter(one -> one.configuration().equals(each.name())).toList()))
                .toList();
    }

    /** Adds or replaces it. With prebuilt workspaces only if a machine could start now, because nobody is asked later. */
    @PutMapping("/v1/configurations/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void put(@PathVariable String name, @RequestBody NewConfiguration request) throws IOException {
        MachineSettings settings = new MachineSettings(request.url(), request.branch(), request.runner(), request.idleSeconds(),
                request.root(), request.model(), request.skills(), request.tools())
                .checked(runs.runners().keySet(), models, skills, tools);
        MachineSettings.checkedName(name);
        boolean prebuild = Boolean.TRUE.equals(request.prebuild());
        if (prebuild) {
            workspaces.checkStart(settings);
        }
        db.sql("""
                insert into configurations (name, url, branch, runner, idle_seconds, root, model, skills, tools, prebuild)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (name) do update set url = excluded.url, branch = excluded.branch, runner = excluded.runner,
                    idle_seconds = excluded.idle_seconds, root = excluded.root, model = excluded.model,
                    skills = excluded.skills, tools = excluded.tools, prebuild = excluded.prebuild
                """)
                .params(name, settings.url(), settings.branch(), settings.runner(),
                        settings.idleSeconds(), settings.root(), settings.model(),
                        String.join(",", settings.skills()), String.join(",", settings.tools()), prebuild)
                .update();
        prebuilds.changed(name, settings, prebuild);
    }

    /** Makes a new prebuilt project folder now. */
    @PostMapping("/v1/configurations/{name}/prebuild")
    @ResponseStatus(HttpStatus.CREATED)
    Run prebuild(@PathVariable String name) throws IOException {
        return prebuilds.build(name);
    }

    /** Only reads the files. */
    @PostMapping("/v1/configurations/check")
    ConfigurationCheck.Result check(@RequestBody MachineSettings settings) throws IOException {
        return workspaces.check(settings);
    }

    /** Also makes the machine, as a run of its own. */
    @PostMapping("/v1/configurations/try")
    @ResponseStatus(HttpStatus.CREATED)
    Run tryOut(@RequestBody MachineSettings settings) throws IOException {
        return workspaces.tryOut(settings);
    }

    @DeleteMapping("/v1/configurations/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        prebuilds.removeAll(name);
        if (db.sql("delete from configurations where name = ?").param(name).update() == 0) {
            throw new BadRequestException("There is no configuration '" + name + "'");
        }
    }
}
