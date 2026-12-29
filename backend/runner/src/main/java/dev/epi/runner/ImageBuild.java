package dev.epi.runner;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * An image that a project describes itself. Building runs the project's commands, so
 * it has the same limits as its container.
 *
 * @param key the same for two builds only if everything that goes into them is the same
 * @param context a {@code .tar} with the files that the build can use
 * @param target the stage to build, or null for the last one
 * @param proxy the outbound proxy with the run's token, or null for a build without a network
 * @param root whether the containers of this image may become root, which on AWS is decided with the image
 */
public record ImageBuild(
        UUID runId, String key, Path context, String dockerfile, String target, Map<String, String> arguments,
        String proxy, double cpu, long memoryBytes, Duration timeout, boolean root) {

    public ImageBuild(UUID runId, String key, Path context, String dockerfile, String target,
            Map<String, String> arguments, String proxy, double cpu, long memoryBytes, Duration timeout) {
        this(runId, key, context, dockerfile, target, arguments, proxy, cpu, memoryBytes, timeout, false);
    }
}
