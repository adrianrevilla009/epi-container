package dev.epi.controlplane;

import dev.epi.schema.EpiConfig;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One command of a run: a step, a hook or a part of the setup.
 *
 * @param title what the log shows
 * @param timeout null for as long as the run may take
 * @param waitFor what a person must do first; such a task has no command. Otherwise null
 * @param agent the AI program that does it, and its model; null for an ordinary command
 */
record Task(String title, List<String> command, Duration timeout, String waitFor, EpiConfig.Agent agent) {

    /**
     * Gives the AI program the spec and the inputs. It may do anything without asking, because
     * the container is what limits it: it can only reach what was approved, and holds no secrets.
     */
    private static final String AI_SCRIPT = """
            command -v "$3" >/dev/null || { echo "This 'agent' step needs the program '$3' in the project's image." >&2; exit 127; }
            [ -f "$1" ] || { echo "The spec $1 does not exist." >&2; exit 127; }
            { cat "$1"; printf '%s' "$2"; } | case "$3" in
              claude) claude -p --dangerously-skip-permissions --output-format stream-json --verbose ;;
              opencode) opencode run --auto --format json ;;
            esac
            """;

    static Task shell(String title, String script, Duration timeout) {
        return new Task(title, List.of("/bin/sh", "-c", script), timeout, null, null);
    }

    static Task of(EpiConfig.Step step, Map<String, String> inputs) {
        if (step.waitFor() != null) {
            return new Task(step.waitFor(), List.of(), null, step.waitFor(), null);
        }
        EpiConfig.Agent agent = step.agent();
        if (agent == null) {
            return shell(step.run(), step.run(), step.timeout());
        }
        var text = new StringBuilder(inputs.isEmpty() ? "" : "\n\nInputs:\n");
        inputs.forEach((name, value) -> text.append("- ").append(name).append(": ").append(value).append('\n'));
        String program = agent.program().name().toLowerCase(Locale.ROOT);
        return new Task("AI works on " + agent.spec() + " with " + program + (agent.model() == null ? "" : " and " + agent.model()),
                List.of("/bin/sh", "-c", AI_SCRIPT, "epi", agent.spec(), text.toString(), program), step.timeout(), null, agent);
    }
}
