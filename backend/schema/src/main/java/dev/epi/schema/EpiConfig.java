package dev.epi.schema;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** A valid {@code epi.yaml}, with defaults filled in. */
public record EpiConfig(Resources resources, Hooks hooks, Map<String, Workflow> workflows, Requests requests) {

    public record Resources(double cpu, long memoryBytes, Duration maxDuration, Duration idlePause) {}

    /** Either command can be null. */
    public record Hooks(String afterStart, String beforeCollect) {}

    public record Workflow(List<String> inputs, List<Step> steps, Keep keep) {}

    /** Exactly one of {@code run} and {@code agentSpec} is set. {@code timeout} can be null. */
    public record Step(String run, String agentSpec, Duration timeout) {}

    /** {@code branch} can be null. */
    public record Keep(String branch, List<String> files) {}

    public record Requests(List<String> network, List<Secret> secrets) {}

    public record Secret(String name, String host) {}
}
