package dev.epi.controlplane;

import dev.epi.controlplane.RunService.Origin;
import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Runs projects from a git server. The CLI sends the files instead. */
@RestController
class ProjectController {

    private final GitServer git;
    private final RunService runs;

    ProjectController(GitServer git, RunService runs) {
        this.git = git;
        this.runs = runs;
    }

    record Question(String url, String branch) {}

    record Workflow(String name, List<String> inputs) {}

    /** What a person needs to know to start a run of exactly this commit. */
    record Project(String url, String commit, List<Workflow> workflows, Set<String> runners) {}

    record StartRequest(String url, String commit, String workflow, String runner, Map<String, String> inputs) {}

    @PostMapping("/v1/projects/look")
    Project look(@RequestBody Question question) throws IOException {
        String url = GitServer.checked(required(question.url(), "url"));
        String commit = git.newestCommit(url, question.branch() == null ? "" : question.branch().strip());
        Path archive = download(url, commit);
        try {
            EpiConfig config = runs.read(archive);
            List<Workflow> workflows = config.workflows().entrySet().stream()
                    .map(entry -> new Workflow(entry.getKey(), entry.getValue().inputs()))
                    .sorted(Comparator.comparing(Workflow::name)).toList();
            return new Project(url, commit, workflows, runs.runners().keySet());
        } finally {
            RunService.delete(archive);
        }
    }

    @PostMapping(path = "/v1/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Run start(@RequestBody StartRequest request) throws IOException {
        String url = GitServer.checked(required(request.url(), "url"));
        String commit = required(request.commit(), "commit");
        // The same names as the CLI gives, so that an approval counts for both.
        String source = url.replaceFirst("\\.git$", "");
        String name = source.substring(source.lastIndexOf('/') + 1);
        Path archive = download(url, commit);
        return runs.start(name, source, required(request.workflow(), "workflow"), required(request.runner(), "runner"),
                request.inputs() == null ? Map.of() : request.inputs(), archive, new Origin(url, commit));
    }

    private Path download(String url, String commit) throws IOException {
        Path archive = Files.createTempFile("epi-project-", ".tar.gz");
        try {
            git.download(url, commit, archive);
            return archive;
        } catch (RuntimeException e) {
            RunService.delete(archive);
            throw e;
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(name + " is required");
        }
        return value;
    }
}
