package dev.epi.runner;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * @param maxLifetime after this long the container ends by itself, even if the backend is gone
 * @param usesGateway whether the container may reach the gateway. It can never reach anything else
 * @param environment variables for everything that runs in the container
 * @param files read-only files for {@link #FILES}, by name
 */
public record ContainerSpec(
        UUID runId, String image, double cpu, long memoryBytes, Duration maxLifetime,
        boolean usesGateway, Map<String, String> environment, Map<String, byte[]> files) {

    public static final String FILES = "/epi/files/";
}
