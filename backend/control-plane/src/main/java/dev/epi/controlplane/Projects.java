package dev.epi.controlplane;

import dev.epi.controlplane.RunService.Origin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Runs of projects that the backend itself gets from a git server. */
@Component
class Projects {

    private final GitServer git;
    private final RunService runs;

    Projects(GitServer git, RunService runs) {
        this.git = git;
        this.runs = runs;
    }

    String newestCommit(String url, String branch) {
        return git.newestCommit(url, branch);
    }

    /** @param url as {@link GitServer#checked} gives it */
    Run start(String url, String commit, String workflow, String runner, Map<String, String> inputs) throws IOException {
        String source = source(url);
        String name = source.substring(source.lastIndexOf('/') + 1);
        return runs.start(name, source, workflow, runner, inputs, download(url, commit), new Origin(url, commit));
    }

    /** Throws what {@link #start} would, without starting anything. */
    void check(String url, String commit, String workflow, String runner, Map<String, String> inputs) throws IOException {
        Path archive = download(url, commit);
        try {
            runs.check(source(url), workflow, runner, inputs, archive);
        } finally {
            RunService.delete(archive);
        }
    }

    /** The same name as the CLI gives, so that an approval counts for both. */
    private static String source(String url) {
        return url.replaceFirst("\\.git$", "");
    }

    /** @return a file that the caller deletes */
    Path download(String url, String commit) throws IOException {
        Path archive = Files.createTempFile("epi-project-", ".tar.gz");
        try {
            git.download(url, commit, archive);
            return archive;
        } catch (RuntimeException e) {
            RunService.delete(archive);
            throw e;
        }
    }
}
