package dev.epi.controlplane;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** One start of a workspace, while its machine runs. */
final class WorkspaceSession {

    final UUID workspace;
    final Duration idleLimit;

    /** Open SSH connections, such as from VS Code. While there is one, the machine is in use. */
    private final AtomicInteger connections = new AtomicInteger();
    private volatile Instant used = Instant.now();

    WorkspaceSession(UUID workspace, Duration idleLimit) {
        this.workspace = workspace;
        this.idleLimit = idleLimit;
    }

    void connected() {
        connections.incrementAndGet();
    }

    void disconnected() {
        used = Instant.now();
        connections.decrementAndGet();
    }

    void used() {
        used = Instant.now();
    }

    /** How long nobody has been connected. Terminals are asked separately. */
    Duration unused() {
        return connections.get() > 0 ? Duration.ZERO : Duration.between(used, Instant.now());
    }
}
