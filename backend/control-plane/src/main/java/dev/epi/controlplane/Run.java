package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code workspaceId} is null for a workflow. {@code branch} is what the workflow's changes should be called, or null if it keeps none.
 * {@code cause} is what started the run if it was not a person, or null.
 * {@code outcome} is known once the work is over; {@code reason} explains anything but success.
 * {@code gitUrl} and {@code gitCommit} are null if the files came from the CLI.
 */
public record Run(
        UUID id,
        String project,
        String source,
        String workflow,
        String runner,
        String branch,
        RunState state,
        Outcome outcome,
        String reason,
        String waitingFor,
        String gitUrl,
        String gitCommit,
        boolean pushed,
        UUID workspaceId,
        String cause,
        Instant createdAt,
        Instant expiresAt,
        Instant finishedAt) {}
