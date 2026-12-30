package dev.epi.controlplane;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WorkspaceController {

    private final Workspaces workspaces;
    private final RunService runs;
    private final Previews previews;

    WorkspaceController(Workspaces workspaces, RunService runs, Previews previews) {
        this.workspaces = workspaces;
        this.runs = runs;
        this.previews = previews;
    }

    record NewWorkspace(String name, String url, String branch, String runner, Long idleSeconds, Boolean root, String model,
            List<String> skills, List<String> tools) {}

    record NewPreview(int port) {}

    record Preview(String url) {}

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
                request.idleSeconds(), request.root(), request.model(), request.skills(), request.tools()));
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

    /** The ports on which something listens in the machine. */
    @GetMapping("/v1/workspaces/{name}/ports")
    List<Integer> ports(@PathVariable String name) {
        RunService.Machine machine = workspaces.machine(name);
        return machine.runner().ports(machine.container());
    }

    /** @return a link that opens the web app on a port once, within the next minutes */
    @PostMapping("/v1/workspaces/{name}/previews")
    Preview preview(@PathVariable String name, @RequestBody NewPreview request,
            @RequestHeader("Authorization") String authorization, HttpServletRequest http) {
        String code = previews.createCode(name, request.port(), authorization.substring(ApiToken.SCHEME.length()));
        return new Preview(PreviewFilter.link(http, name, request.port(), code));
    }

    @DeleteMapping("/v1/workspaces/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        workspaces.delete(name);
    }
}
