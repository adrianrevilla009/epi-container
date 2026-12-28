package dev.epi.controlplane;

import dev.epi.runner.Runner;
import dev.epi.schema.EpiConfig;
import dev.epi.schema.EpiConfigParser;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Carries out runs, each on its own thread, from request to destroyed container. */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);
    private static final Duration SHUTDOWN_PATIENCE = Duration.ofSeconds(15);

    private final RunStore store;
    private final Map<String, Runner> runners = new LinkedHashMap<>();
    private final EpiConfigParser parser;
    private final Approvals approvals;
    private final Gateway gateway;
    private final SavedRuns savedRuns;
    private final Costs costs;
    private final EpiProperties.Limits limits;
    private final Semaphore slots;
    /** Runs that a thread of this process takes care of. Cleanup leaves these alone until they expire. */
    private final Map<UUID, ActiveRun> active = new ConcurrentHashMap<>();

    /** Where the backend itself got a project from. */
    record Origin(String url, String commit) {}

    RunService(RunStore store, List<Runner> runners, EpiConfigParser parser, Approvals approvals, Gateway gateway,
            SavedRuns savedRuns, Costs costs, EpiProperties properties) {
        this.store = store;
        // In this order, because the app offers the first one, and only the local one is free.
        runners.forEach(runner -> this.runners.put(runner.name(), runner));
        this.parser = parser;
        this.approvals = approvals;
        this.gateway = gateway;
        this.savedRuns = savedRuns;
        this.costs = costs;
        this.limits = properties.limits();
        this.slots = new Semaphore(limits.maxRunning(), true);
    }

    /**
     * Checks the request and starts the run in the background.
     *
     * @param source where the project comes from, such as its repository. Approvals belong to it
     * @param archive the project; this method takes over the file and deletes it
     * @param origin null if the files came from the CLI
     */
    public Run start(String project, String source, String workflow, String runnerName, Map<String, String> inputs,
            Path archive, Origin origin) {
        boolean started = false;
        try {
            Runner runner = runner(runnerName);
            RunPlan plan = plan(source, workflow, inputs, archive);
            UUID id = UUID.randomUUID();
            var activeRun = new ActiveRun();
            // Before the database knows the run, or cleanup could take it for an abandoned one.
            active.put(id, activeRun);
            Run run;
            try {
                run = store.create(id, project, source, workflow, runnerName, plan.branchFor(id, workflow),
                        plan.resources(), origin);
            } catch (RuntimeException e) {
                active.remove(id);
                throw e;
            }
            launch(id, activeRun, runner, archive, new RunWork(id, activeRun, plan, inputs, runner, archive, null,
                    store, gateway, savedRuns, limits));
            started = true;
            return run;
        } finally {
            if (!started) {
                delete(archive);
            }
        }
    }

    EpiConfig read(Path archive) {
        return RunPlan.read(archive, parser);
    }

    private Runner runner(String name) {
        Runner runner = runners.get(name);
        if (runner == null) {
            throw new BadRequestException("There is no runner '" + name + "'. Available: " + String.join(", ", runners.keySet()));
        }
        return runner;
    }

    private RunPlan plan(String source, String workflow, Map<String, String> inputs, Path archive) {
        costs.checkLimit();
        RunPlan plan = RunPlan.create(archive, workflow, inputs, parser, limits);
        approvals.check(source, plan.requests().describe());
        gateway.checkAvailable(plan.requests());
        return plan;
    }

    /** @param temporary deleted at the end; null if there is nothing to delete */
    private void launch(UUID id, ActiveRun run, Runner runner, Path temporary, RunWork work) {
        run.start(Thread.ofVirtual().name("run-" + id).unstarted(() -> {
            try {
                carryOut(id, run, runner, work);
            } finally {
                if (temporary != null) {
                    delete(temporary);
                }
                active.remove(id);
            }
        }));
    }

    /** Pauses a run after the step that it is working on. */
    public void pause(UUID id) {
        ActiveRun run = active.get(id);
        if (run == null) {
            throw new BadRequestException("This run is not running");
        }
        run.requestPause();
    }

    /** Continues a paused run, in its container or, if that is gone, in a new one. */
    public void resume(UUID id) {
        ActiveRun paused = active.get(id);
        if (paused != null) {
            if (!paused.resume()) {
                throw new BadRequestException("This run is not paused");
            }
            return;
        }
        var activeRun = new ActiveRun();
        if (active.putIfAbsent(id, activeRun) != null) {
            throw new BadRequestException("This run is already being resumed");
        }
        boolean started = false;
        try {
            Run run = store.find(id).orElseThrow();
            if (run.state() != RunState.SAVED) {
                throw new BadRequestException("This run is not paused");
            }
            Runner runner = runner(run.runner());
            SavedRuns.SavedRun saved = savedRuns.load(id);
            RunPlan plan = plan(run.source(), run.workflow(), saved.inputs(), saved.project());
            launch(id, activeRun, runner, null, new RunWork(id, activeRun, plan, saved.inputs(), runner, saved.project(),
                    saved, store, gateway, savedRuns, limits));
            started = true;
        } finally {
            if (!started) {
                active.remove(id);
            }
        }
    }

    /** Asks a run to stop. Its container is destroyed shortly after. Does nothing if the run is already over. */
    public void cancel(UUID id) {
        ActiveRun run = active.get(id);
        if (run != null) {
            run.cancel();
        } else if (store.find(id).orElseThrow().state() == RunState.SAVED) {
            endSaved(id, "Cancelled");
        }
    }

    /** Ends a run that has no container. */
    void endSaved(UUID id, String reason) {
        store.setOutcome(id, Outcome.CANCELLED, reason);
        store.transition(id, RunState.FAILED, reason);
        store.transition(id, RunState.DESTROYED, null);
        savedRuns.delete(id);
    }

    /** An orderly shutdown leaves no containers behind, and paused runs can go on later. After a crash, {@link Cleanup} does this. */
    @PreDestroy
    void cancelAll() throws InterruptedException {
        List<ActiveRun> running = List.copyOf(active.values());
        running.forEach(ActiveRun::shutDown);
        for (ActiveRun run : running) {
            run.await(SHUTDOWN_PATIENCE);
        }
    }

    boolean isActive(UUID id) {
        return active.containsKey(id);
    }

    boolean isExpired(UUID id) {
        ActiveRun run = active.get(id);
        return run != null && run.isExpired();
    }

    Map<String, Runner> runners() {
        return runners;
    }

    private void carryOut(UUID id, ActiveRun run, Runner runner, RunWork work) {
        boolean hasSlot = false;
        boolean saved = false;
        try {
            slots.acquire();
            hasSlot = true;
            saved = !work.carryOut();
        } catch (Exception e) {
            run.close();
            if (work.canStillGoBack() && (!run.cancelled() || run.shuttingDown())) {
                log.warn("Run {} could not continue", id, e);
                work.note("The run could not continue and is still saved: " + e.getMessage());
                saved = true;
            } else {
                fail(id, run, e);
            }
        } finally {
            run.close();
            finish(id, runner, saved ? RunState.SAVED : RunState.DESTROYED);
            if (hasSlot) {
                slots.release();
            }
        }
    }

    private void fail(UUID id, ActiveRun run, Exception cause) {
        try {
            String reason;
            if (run.cancelled()) {
                reason = "Cancelled";
                store.setOutcome(id, Outcome.CANCELLED, reason);
            } else if (run.isExpired()) {
                reason = "The run reached its maximum duration";
            } else {
                log.warn("Run {} failed", id, cause);
                reason = cause.getMessage() == null ? cause.toString() : cause.getMessage();
            }
            store.transition(id, RunState.FAILED, reason);
        } catch (RuntimeException e) {
            log.error("Could not record that run {} failed; cleanup will", id, e);
        }
    }

    private void finish(UUID id, Runner runner, RunState end) {
        try {
            runner.destroy(id);
            // A run that never got its turn to continue is still saved.
            if (store.find(id).orElseThrow().state() != end) {
                store.transition(id, end, null);
            }
            if (end == RunState.DESTROYED) {
                savedRuns.delete(id);
            }
        } catch (RuntimeException e) {
            log.error("Could not finish run {}; cleanup will", id, e);
        }
    }

    static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Could not delete {}", file, e);
        }
    }
}
