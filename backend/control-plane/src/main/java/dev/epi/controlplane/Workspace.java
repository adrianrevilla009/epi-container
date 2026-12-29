package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/**
 * A saved configuration for a machine that a person works in. The settings are as in {@link MachineSettings}.
 */
public record Workspace(
        UUID id, String name, String url, String branch, String runner, long idleSeconds, boolean root, String model,
        Instant createdAt) {}
