package dev.epi.controlplane;

import java.time.Duration;
import java.time.Instant;

/** A server did not answer, or not now. The same can work later, without a person changing anything. */
class UnreachableException extends BadRequestException {

    private final Instant retryAt;

    UnreachableException(String message) {
        this(message, Instant.now().plus(Duration.ofMinutes(1)));
    }

    UnreachableException(String message, Instant retryAt) {
        super(message);
        this.retryAt = retryAt;
    }

    Instant retryAt() {
        return retryAt;
    }
}
