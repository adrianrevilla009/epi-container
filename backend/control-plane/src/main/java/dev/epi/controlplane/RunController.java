package dev.epi.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/v1/runs")
class RunController {

    private static final int LOG_PAGE = 500;

    private final RunService runs;
    private final RunStore store;
    private final Audit audit;
    private final GitServer git;

    RunController(RunService runs, RunStore store, Audit audit, GitServer git) {
        this.runs = runs;
        this.store = store;
        this.audit = audit;
        this.git = git;
    }

    record StartRequest(String project, String source, String workflow, String runner, Map<String, String> inputs) {}

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Run start(@RequestPart StartRequest request, @RequestPart MultipartFile archive) throws IOException {
        if (request.project() == null || request.source() == null || request.workflow() == null || request.runner() == null) {
            throw new BadRequestException("project, source, workflow and runner are required");
        }
        Path file = Files.createTempFile("epi-project-", ".tar.gz");
        archive.transferTo(file);
        Map<String, String> inputs = request.inputs() == null ? Map.of() : request.inputs();
        return runs.start(request.project(), request.source(), request.workflow(), request.runner(), inputs, file, null);
    }

    @GetMapping
    List<Run> list() {
        return store.newest(50);
    }

    @GetMapping("/{id}")
    Run get(@PathVariable UUID id) {
        return store.find(id).orElseThrow(NotFound::new);
    }

    @GetMapping("/{id}/events")
    List<RunStore.Event> events(@PathVariable UUID id) {
        get(id);
        return store.events(id);
    }

    @GetMapping("/{id}/audit")
    List<Audit.Entry> audit(@PathVariable UUID id) {
        get(id);
        return audit.of(id);
    }

    @GetMapping("/{id}/logs")
    List<RunStore.LogEntry> logs(@PathVariable UUID id, @RequestParam(defaultValue = "0") long after) {
        get(id);
        return store.logs(id, after, LOG_PAGE);
    }

    @GetMapping("/{id}/results")
    ResponseEntity<byte[]> results(@PathVariable UUID id) {
        byte[] archive = store.results(id).orElseThrow(NotFound::new);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/gzip")).body(archive);
    }

    @GetMapping("/{id}/patch")
    ResponseEntity<byte[]> patch(@PathVariable UUID id) {
        byte[] patch = store.patch(id).orElseThrow(NotFound::new);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).body(patch);
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void cancel(@PathVariable UUID id) {
        get(id);
        runs.cancel(id);
    }

    @PostMapping("/{id}/pause")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void pause(@PathVariable UUID id) {
        get(id);
        runs.pause(id);
    }

    @PostMapping("/{id}/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void resume(@PathVariable UUID id) {
        get(id);
        runs.resume(id);
    }

    /** Pushes the run's changes as a new branch to where its project came from. */
    @PostMapping("/{id}/push")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void push(@PathVariable UUID id) {
        Run run = get(id);
        if (run.state() != RunState.DESTROYED) {
            throw new BadRequestException("This run is not over yet");
        }
        byte[] patch = store.patch(id).orElseThrow(NotFound::new);
        if (run.gitUrl() == null || patch.length == 0) {
            throw new BadRequestException(run.gitUrl() == null
                    ? "This run's files came from the CLI, which creates the branch" : "This run changed nothing");
        }
        git.push(run.gitUrl(), run.gitCommit(), patch, run.branch(), run.workflow() + " by Epi\n\nRun " + id);
        store.setPushed(id);
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    private static class NotFound extends RuntimeException {}
}
