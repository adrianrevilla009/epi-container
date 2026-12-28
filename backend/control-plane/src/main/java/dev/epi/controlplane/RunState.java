package dev.epi.controlplane;

import java.util.Set;

/**
 * Where a run is in its life. {@code DESTROYED} is the only end: its container is certainly gone.
 * {@code SAVED} has no container either, but the run can go on in a new one.
 */
public enum RunState {
    REQUESTED, PROVISIONING, PREPARING, RUNNING, PAUSED, SAVED, COLLECTING, FAILED, DESTROYED;

    private Set<RunState> next() {
        return switch (this) {
            case REQUESTED -> Set.of(PROVISIONING, FAILED);
            case PROVISIONING -> Set.of(PREPARING, SAVED, FAILED);
            case PREPARING -> Set.of(RUNNING, SAVED, FAILED);
            case RUNNING -> Set.of(PAUSED, COLLECTING, FAILED);
            case PAUSED -> Set.of(RUNNING, SAVED, FAILED);
            case SAVED -> Set.of(PROVISIONING, FAILED);
            case COLLECTING -> Set.of(DESTROYED, FAILED);
            case FAILED -> Set.of(DESTROYED);
            case DESTROYED -> Set.of();
        };
    }

    public boolean canBecome(RunState state) {
        return next().contains(state);
    }
}
