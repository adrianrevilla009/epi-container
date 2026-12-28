package dev.epi.controlplane;

import dev.epi.runner.Runner;
import dev.epi.runner.RunnerException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Destroys containers that nothing takes care of any more, and closes their runs.
 * That happens when the backend was killed, when destroying failed, or when a run expired.
 * It compares what exists with the database, so it does not matter how things went wrong.
 */
@Component
public class Cleanup {

    private static final Logger log = LoggerFactory.getLogger(Cleanup.class);

    private final RunStore store;
    private final RunService runs;
    private final SavedRuns savedRuns;
    private final Duration keepSaved;
    private final WorkspaceStore workspaces;
    private final long maxSaved;

    Cleanup(RunStore store, RunService runs, SavedRuns savedRuns, EpiProperties properties, SingleInstance onlyBackend,
            WorkspaceStore workspaces) {
        // SingleInstance is a parameter so that it is certain to hold: with a second
        // backend on the same database, each would clean up the other's runs.
        this.store = store;
        this.runs = runs;
        this.savedRuns = savedRuns;
        this.keepSaved = properties.limits().keepSaved();
        this.workspaces = workspaces;
        this.maxSaved = properties.limits().maxSavedSize().toBytes();
    }

    @EventListener(ContextRefreshedEvent.class)
    @Scheduled(fixedDelayString = "${epi.cleanup-interval}", initialDelayString = "${epi.cleanup-interval}")
    public void cleanUp() {
        for (Runner runner : runs.runners().values()) {
            try {
                cleanUp(runner);
            } catch (RuntimeException e) {
                log.warn("Cleanup on '{}' failed and will be tried again", runner.name(), e);
            }
        }
    }

    private void cleanUp(Runner runner) {
        for (UUID run : runner.list()) {
            if (!runs.isActive(run) || runs.isExpired(run)) {
                if (!runs.isActive(run) && !rescue(runner, run)) {
                    continue;
                }
                log.info("Destroying what is left of run {}", run);
                runner.destroy(run);
            }
        }
        for (UUID run : store.savedBefore(Instant.now().minus(keepSaved))) {
            if (!runs.isActive(run)) {
                runs.endSaved(run, "Nobody continued this run in time");
            }
        }
        for (Run run : store.unfinished()) {
            if (run.runner().equals(runner.name()) && !runs.isActive(run.id()) && !runner.list().contains(run.id())) {
                close(run);
            }
        }
    }

    /**
     * Saves the project folder of a workspace whose machine is still there after a crash.
     *
     * @return whether the machine may be destroyed
     */
    private boolean rescue(Runner runner, UUID id) {
        Run run = store.find(id).orElse(null);
        if (run == null || run.workspaceId() == null
                || (run.state() != RunState.RUNNING && run.state() != RunState.COLLECTING)) {
            return true;
        }
        var container = runner.find(id);
        if (container.isEmpty()) {
            return true;
        }
        try {
            workspaces.save(run.workspaceId(), file -> runner.saveWorkspace(container.get(), maxSaved, file));
            log.info("Saved the project folder of run {}", id);
            return true;
        } catch (IOException | RunnerException e) {
            log.error("Could not save the project folder of run {}; its machine stays until that works", id, e);
            return false;
        }
    }

    private void close(Run listed) {
        // It can have ended by itself since it was listed.
        Run run = store.find(listed.id()).orElseThrow();
        if (run.state() == RunState.DESTROYED) {
            return;
        }
        if (run.state().canBecome(RunState.SAVED) && savedRuns.exists(run.id())) {
            store.transition(run.id(), RunState.SAVED, null);
            return;
        }
        if (run.state() != RunState.FAILED) {
            store.transition(run.id(), RunState.FAILED, "The backend stopped during this run");
        }
        store.transition(run.id(), RunState.DESTROYED, null);
        savedRuns.delete(run.id());
    }
}
