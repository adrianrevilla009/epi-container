package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/**
 * A saved configuration for a machine that a person works in.
 *
 * @param branch empty for the default branch
 * @param root whether its machines have root and Docker. Only its owner says so, never the repository
 * @param idleSeconds how long the machine may be idle before it is stopped
 */
public record Workspace(
        UUID id, String name, String url, String branch, String runner, long idleSeconds, boolean root,
        Instant createdAt) {}
