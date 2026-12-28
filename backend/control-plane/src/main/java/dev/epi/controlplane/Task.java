package dev.epi.controlplane;

import dev.epi.schema.EpiConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * One command of a run: a step, a hook or a part of the setup.
 *
 * @param title what the log shows
 * @param timeout null for as long as the run may take
 * @param waitFor what a person must do first; such a task has no command. Otherwise null
 * @param ai whether the output is Claude Code's event stream
 */
record Task(String title, List<String> command, Duration timeout, String waitFor, boolean ai) {

    /**
     * Gives Claude Code the spec and the inputs. It may do anything without asking, because
     * the container is what limits it: it can only reach what was approved, and holds no secrets.
     */
    private static final String AI_SCRIPT = """
            command -v claude >/dev/null || { echo "An 'agent' step needs Claude Code in the project's image." >&2; exit 127; }
            [ -f "$1" ] || { echo "The spec $1 does not exist." >&2; exit 127; }
            { cat "$1"; printf '%s' "$2"; } | claude -p --dangerously-skip-permissions --output-format stream-json --verbose
            """;

    static Task shell(String title, String script, Duration timeout) {
        return new Task(title, List.of("/bin/sh", "-c", script), timeout, null, false);
    }

    static Task of(EpiConfig.Step step, Map<String, String> inputs) {
        if (step.waitFor() != null) {
            return new Task(step.waitFor(), List.of(), null, step.waitFor(), false);
        }
        if (step.agentSpec() == null) {
            return shell(step.run(), step.run(), step.timeout());
        }
        var text = new StringBuilder(inputs.isEmpty() ? "" : "\n\nInputs:\n");
        inputs.forEach((name, value) -> text.append("- ").append(name).append(": ").append(value).append('\n'));
        return new Task("AI works on " + step.agentSpec(),
                List.of("/bin/sh", "-c", AI_SCRIPT, "epi", step.agentSpec(), text.toString()), step.timeout(), null, true);
    }
}
