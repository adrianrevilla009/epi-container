package dev.epi.controlplane;

import java.util.Set;

/** Where a run is in its life. {@code DESTROYED} is the only end: its container is certainly gone. */
public enum RunState {
    REQUESTED, PROVISIONING, PREPARING, RUNNING, PAUSED, COLLECTING, FAILED, DESTROYED;

    private Set<RunState> next() {
        return switch (this) {
            case REQUESTED -> Set.of(PROVISIONING, FAILED);
            case PROVISIONING -> Set.of(PREPARING, FAILED);
            case PREPARING -> Set.of(RUNNING, FAILED);
            case RUNNING -> Set.of(PAUSED, COLLECTING, FAILED);
            case PAUSED -> Set.of(RUNNING, FAILED);
            case COLLECTING -> Set.of(DESTROYED, FAILED);
            case FAILED -> Set.of(DESTROYED);
            case DESTROYED -> Set.of();
        };
    }

    public boolean canBecome(RunState state) {
        return next().contains(state);
    }
}
