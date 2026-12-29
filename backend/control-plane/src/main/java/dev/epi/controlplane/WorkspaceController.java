package dev.epi.controlplane;

import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WorkspaceController {

    private final Workspaces workspaces;
    private final RunService runs;

    WorkspaceController(Workspaces workspaces, RunService runs) {
        this.workspaces = workspaces;
        this.runs = runs;
    }

    record NewWorkspace(String name, String url, String branch, String runner, Long idleSeconds, Boolean root, String model) {}

    /** Where a workspace or a run can be. */
    @GetMapping("/v1/runners")
    java.util.Set<String> runners() {
        return runs.runners().keySet();
    }

    @GetMapping("/v1/workspaces")
    List<Workspaces.View> all() {
        return workspaces.all();
    }

    @GetMapping("/v1/workspaces/{name}")
    Workspaces.View one(@PathVariable String name) {
        return workspaces.view(name);
    }

    @PostMapping("/v1/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    Workspaces.View create(@RequestBody NewWorkspace request) {
        return workspaces.create(request.name(), new MachineSettings(request.url(), request.branch(), request.runner(),
                request.idleSeconds(), request.root(), request.model()));
    }

    @PatchMapping("/v1/workspaces/{name}")
    Workspaces.View change(@PathVariable String name, @RequestBody MachineSettings change) {
        return workspaces.change(name, change);
    }

    @PostMapping("/v1/workspaces/{name}/start")
    Workspaces.View start(@PathVariable String name) throws IOException {
        return workspaces.start(name);
    }

    @PostMapping("/v1/workspaces/{name}/stop")
    Workspaces.View stop(@PathVariable String name) {
        return workspaces.stop(name);
    }

    @DeleteMapping("/v1/workspaces/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        workspaces.delete(name);
    }
}
