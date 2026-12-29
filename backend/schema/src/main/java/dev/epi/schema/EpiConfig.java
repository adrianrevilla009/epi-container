package dev.epi.schema;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** A valid {@code epi.yaml}, with defaults filled in. */
public record EpiConfig(Resources resources, Hooks hooks, Map<String, Workflow> workflows, Requests requests) {

    /** The models that its steps name. */
    public List<String> models() {
        return workflows.values().stream().flatMap(workflow -> workflow.steps().stream())
                .filter(step -> step.agent() != null && step.agent().model() != null)
                .map(step -> step.agent().model()).distinct().sorted().toList();
    }

    public record Resources(double cpu, long memoryBytes, Duration maxDuration) {}

    /** Any command can be null. */
    public record Hooks(
            String preInit, String preConfigure, String afterStart, String beforeCollect, String preDestroy) {}

    public record Workflow(List<String> inputs, List<Step> steps, Keep keep) {}

    /**
     * Exactly one of {@code run}, {@code agent} and {@code waitFor} is set.
     *
     * @param waitFor the run pauses, shows this to the person and goes on when they say so
     * @param timeout can be null
     */
    public record Step(String run, Agent agent, String waitFor, Duration timeout) {}

    /**
     * @param spec the file that says what to do
     * @param program which AI program does it
     * @param model null for the program's own default
     */
    public record Agent(String spec, Program program, String model) {}

    public enum Program { CLAUDE, OPENCODE }

    /** {@code branch} can be null. */
    public record Keep(String branch, List<String> files) {}

    /** What the project wants to reach outside its container. */
    public record Requests(boolean ai, List<String> network, List<Secret> secrets) {

        /** One line for each request, always in the same order. This is what a person approves. */
        public List<String> describe() {
            var lines = new TreeSet<String>();
            if (ai) {
                lines.add("use the AI, paid with your key");
            }
            network.forEach(host -> lines.add("reach " + host));
            secrets.forEach(secret -> lines.add("use the secret " + secret.name() + " with " + secret.host()));
            return List.copyOf(lines);
        }
    }

    public record Secret(String name, String host) {}
}
