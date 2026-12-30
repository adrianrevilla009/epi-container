package dev.epi.runner;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * @param maxLifetime after this long the container ends by itself, even if the backend is gone
 * @param usesGateway whether the container may reach the gateway. It can never reach anything else
 * @param environment variables for everything that runs in the container
 * @param files read-only files for {@link #FILES}, by their name there, such as {@code a.pem} or {@code folder/b.sh}. One
 *        that begins with {@code #!} can be carried out
 * @param root whether the user in the container may become root, and run containers in it
 */
public record ContainerSpec(
        UUID runId, String image, double cpu, long memoryBytes, Duration maxLifetime,
        boolean usesGateway, Map<String, String> environment, Map<String, byte[]> files, boolean root) {

    public ContainerSpec(UUID runId, String image, double cpu, long memoryBytes, Duration maxLifetime,
            boolean usesGateway, Map<String, String> environment, Map<String, byte[]> files) {
        this(runId, image, cpu, memoryBytes, maxLifetime, usesGateway, environment, files, false);
    }


    public static final String FILES = "/epi/files/";
}
