package dev.epi.controlplane;

import dev.epi.runner.Command;
import dev.epi.runner.ExecResult;
import dev.epi.runner.OutputListener;
import dev.epi.runner.Runner;
import dev.epi.runner.RunnerException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Finds out what a run changed in the project, as a git patch. The container has no way to push:
 * the patch comes out through the backend, and whoever started the run turns it into a branch.
 */
final class Changes {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    /** The project arrives without its history, so this commit stands for the state it came in. */
    private static final String REMEMBER = """
            command -v git >/dev/null || { echo "'keep.branch' needs git in the project's image" >&2; exit 127; }
            git init -q && git config user.name Epi && git config user.email epi@localhost &&
            git add -A -f && git commit -q --allow-empty -m "The project as it was given to Epi" && git rev-parse HEAD
            """;
    /** Compares files, not commits, so it does not matter whether the steps committed anything. */
    private static final String COMPARE = "git add -A && git diff --cached --binary --full-index --no-ext-diff --no-color \"$1\"";

    private final Runner runner;
    private final String container;
    private final long limit;
    private final String startCommit;

    /** @param startCommit what an earlier {@link #start} gave, in this workspace */
    Changes(Runner runner, String container, long limit, String startCommit) {
        this.runner = runner;
        this.container = container;
        this.limit = limit;
        this.startCommit = startCommit;
    }

    /** Call this before anything in the container can change the project. */
    static Changes start(Runner runner, String container, long limit) {
        byte[] commit = new Changes(runner, container, limit, null).run(REMEMBER);
        return new Changes(runner, container, limit, new String(commit, StandardCharsets.UTF_8).strip());
    }

    String startCommit() {
        return startCommit;
    }

    /** @return the patch, empty if nothing changed */
    byte[] patch() {
        return run(COMPARE, startCommit);
    }

    private byte[] run(String script, String... arguments) {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        var command = new ArrayList<>(List.of("/bin/sh", "-c", script, "epi"));
        command.addAll(List.of(arguments));
        ExecResult result = runner.exec(container, new Command(command, Map.of(), TIMEOUT), (stream, data) -> {
            var target = stream == OutputListener.Stream.STDOUT ? output : errors;
            if (target.size() + data.length > limit) {
                throw new RunnerException("The changes are larger than the allowed size");
            }
            target.writeBytes(data);
        });
        if (!result.succeeded()) {
            throw new RunnerException("The changes can't be kept: " + errors.toString(StandardCharsets.UTF_8).strip());
        }
        return output.toByteArray();
    }
}
