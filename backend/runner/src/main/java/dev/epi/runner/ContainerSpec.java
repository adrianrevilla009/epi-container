package dev.epi.runner;

import java.time.Duration;
import java.util.UUID;

/** @param maxLifetime after this long the container ends by itself, even if the backend is gone */
public record ContainerSpec(UUID runId, String image, double cpu, long memoryBytes, Duration maxLifetime) {}
