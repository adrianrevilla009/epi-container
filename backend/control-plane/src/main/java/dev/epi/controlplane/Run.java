package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/** {@code outcome} is known once the work is over; {@code reason} explains anything but success. */
public record Run(
        UUID id,
        String project,
        String source,
        String workflow,
        String runner,
        RunState state,
        Outcome outcome,
        String reason,
        Instant createdAt,
        Instant expiresAt,
        Instant finishedAt) {}
