package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code branch} is what the workflow's changes should be called, or null if it keeps none.
 * {@code outcome} is known once the work is over; {@code reason} explains anything but success.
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
        Instant createdAt,
        Instant expiresAt,
        Instant finishedAt) {}
