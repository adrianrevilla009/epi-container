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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Carries out runs, each on its own thread, from request to destroyed container. */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);
    private static final Duration SHUTDOWN_PATIENCE = Duration.ofSeconds(45);

    private final RunStore store;
    private final Map<String, Runner> runners = new LinkedHashMap<>();
    private final EpiConfigParser parser;
    private final Approvals approvals;
    private final Gateway gateway;
    private final SavedRuns savedRuns;
    private final Budgets budgets;
    private final Models models;
    private final Skills skills;
    private final Tools tools;
    private final Features features;
    private final EpiProperties.Limits limits;
    private final Semaphore slots;
    /** The machines that people work in, by their run. */
    private final Map<UUID, WorkspaceSession> sessions = new ConcurrentHashMap<>();
    private final WorkspaceStore workspaces;
    private final Map<UUID, RunWork> works = new ConcurrentHashMap<>();
    /** Runs that a thread of this process takes care of. Cleanup leaves these alone until they expire. */
    private final Map<UUID, ActiveRun> active = new ConcurrentHashMap<>();

    /** Where the backend itself got a project from. */
    record Origin(String url, String commit) {}

    RunService(RunStore store, List<Runner> runners, EpiConfigParser parser, Approvals approvals, Gateway gateway,
            SavedRuns savedRuns, Budgets budgets, EpiProperties properties, WorkspaceStore workspaces, Features features,
            Models models, Skills skills, Tools tools) {
        this.store = store;
        this.workspaces = workspaces;
        // In this order, because the app offers the first one, and only the local one is free.
        runners.forEach(runner -> this.runners.put(runner.name(), runner));
        this.parser = parser;
        this.approvals = approvals;
        this.gateway = gateway;
        this.savedRuns = savedRuns;
        this.budgets = budgets;
        this.models = models;
        this.skills = skills;
        this.tools = tools;
        this.features = features;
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
        RunPlan plan;
        try {
            runner(runnerName);
            plan = plan(source, workflow, inputs, archive);
        } catch (RuntimeException e) {
            delete(archive);
            throw e;
        }
        return launch(project, source, workflow, runnerName, inputs, archive, plan, origin, List.of(archive), work -> {});
    }

    /**
     * What a machine is made from, read from one commit and checked.
     *
     * @param files the files of the commit; the method that starts the machine takes over the file and deletes it
     */
    record Prepared(String source, RunPlan plan, Origin origin, Path files) {

        String name() {
            return source.substring(source.lastIndexOf('/') + 1);
        }
    }

    /**
     * Prepares the machine of a workspace, and destroys it once that worked or failed.
     *
     * @param workflow what the run is called
     * @param content the project folder; this method takes over the file and deletes it
     * @param keeper gets the project folder if it worked; or null
     */
    Run startTrial(String workflow, String runnerName, Path content, Prepared ready, RunWork.FolderKeeper keeper) {
        return launch(ready.name(), ready.source(), workflow, runnerName, Map.of(), content, ready.plan(), ready.origin(),
                List.of(content, ready.files()), work -> {
                    work.buildImageFrom(ready.files());
                    work.keepFolder(keeper);
                });
    }

    /** Says why a run could not start now, by throwing it. */
    void check(String source, String workflow, String runnerName, Map<String, String> inputs, Path archive) {
        runner(runnerName);
        plan(source, workflow, inputs, archive);
    }

    private Run launch(String project, String source, String workflow, String runnerName, Map<String, String> inputs,
            Path archive, RunPlan plan, Origin origin, List<Path> temporary, Consumer<RunWork> more) {
        boolean started = false;
        try {
            Runner runner = runner(runnerName);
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
            var work = new RunWork(id, activeRun, plan, inputs, runner, archive, null, store, gateway, savedRuns, limits,
                    features);
            more.accept(work);
            launch(id, activeRun, runner, temporary, work);
            started = true;
            return run;
        } finally {
            if (!started) {
                temporary.forEach(RunService::delete);
            }
        }
    }

    /**
     * Starts the machine of a workspace, in the background.
     *
     * @param content what the project folder starts with; this method takes over the file
     * @param temporary whether {@code content} is deleted when the run is over
     * @param note the first line of its log; or null
     */
    Run startWorkspace(Workspace workspace, Path content, boolean temporary, Prepared ready, String note) {
        RunPlan plan = ready.plan();
        List<Path> files = temporary ? List.of(content, ready.files()) : List.of(ready.files());
        UUID id = UUID.randomUUID();
        var activeRun = new ActiveRun();
        active.put(id, activeRun);
        boolean started = false;
        try {
            Runner runner = runner(workspace.runner());
            Run run = store.create(id, workspace.name(), ready.source(), "workspace", workspace.runner(), null,
                    plan.resources(), ready.origin());
            store.setWorkspace(id, workspace.id());
            var work = new RunWork(id, activeRun, plan, Map.of(), runner, content, null, store, gateway, savedRuns, limits,
                    features);
            var session = new WorkspaceSession(workspace.id(), Duration.ofSeconds(workspace.idleSeconds()));
            work.workIn(session, workspaces);
            work.buildImageFrom(ready.files());
            if (note != null) {
                work.note(note);
            }
            sessions.put(id, session);
            launch(id, activeRun, runner, files, work);
            started = true;
            return store.find(run.id()).orElseThrow();
        } finally {
            if (!started) {
                active.remove(id);
                files.forEach(RunService::delete);
            }
        }
    }

    /** What a workspace needs to start, checked like a workflow. */
    RunPlan planWorkspace(UUID workspace, String source, Path project, boolean root, String model, List<String> ticked,
            List<String> tickedTools, java.util.function.UnaryOperator<EpiConfig.Requests> more) {
        budgets.check(workspace);
        models.checkedChoice(model); // it can have been removed since
        var ai = new Gateway.Ai(model, models.isOwn(model), skills.ticked(ticked));
        RunPlan plan = RunPlan.workspace(project, parser, limits, root, ai);
        gateway.checkAvailable(tools.add(plan.requests(), tickedTools), workspace, ai.localOnly());
        EpiConfig.Requests asked = more.apply(plan.requests());
        approvals.check(source, asked.describe());
        // What a person ticked is not the repository's wish, so it needs no approval beside the tick.
        return plan.withTools(tools.installed(tickedTools), tools.add(asked, tickedTools));
    }

    /** Asks a workspace to save and stop. */
    void stop(UUID run) {
        ActiveRun running = active.get(run);
        if (running != null) {
            running.requestStop();
        }
    }

    /** @return the machine of a run, if a person can connect to it now */
    Optional<Machine> machine(UUID run) {
        WorkspaceSession session = sessions.get(run);
        RunWork work = works.get(run);
        if (session == null || work == null || store.find(run).orElseThrow().state() != RunState.RUNNING) {
            return Optional.empty();
        }
        return Optional.of(new Machine(runner(store.find(run).orElseThrow().runner()), work.container(), session));
    }

    record Machine(Runner runner, String container, WorkspaceSession session) {}

    record Container(UUID run, Runner runner, String id) {}

    /** The containers in which something can run now. */
    List<Container> withContainer() {
        return store.unfinished().stream()
                .filter(run -> run.state() == RunState.PREPARING || run.state() == RunState.RUNNING)
                .flatMap(run -> {
                    RunWork work = works.get(run.id());
                    String container = work == null ? null : work.container();
                    return container == null ? java.util.stream.Stream.empty()
                            : java.util.stream.Stream.of(new Container(run.id(), runner(run.runner()), container));
                }).toList();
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
        budgets.check(null);
        RunPlan plan = RunPlan.create(archive, workflow, inputs, parser, limits);
        approvals.check(source, plan.requests().describe());
        plan.models().forEach(models::checkedChoice);
        // Then the run needs no key, and can't use the AI provider by mistake.
        boolean localOnly = plan.everyAgentNamesAModel() && plan.models().stream().allMatch(models::isOwn);
        gateway.checkAvailable(plan.requests(), null, localOnly);
        return plan.withAi(new Gateway.Ai("", localOnly));
    }

    /** @param temporary deleted at the end */
    private void launch(UUID id, ActiveRun run, Runner runner, List<Path> temporary, RunWork work) {
        works.put(id, work);
        run.start(Thread.ofVirtual().name("run-" + id).unstarted(() -> {
            try {
                carryOut(id, run, runner, work);
            } finally {
                works.remove(id);
                sessions.remove(id);
                temporary.forEach(RunService::delete);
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
        if (sessions.containsKey(id)) {
            throw new BadRequestException("A workspace can be stopped, not paused");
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
            launch(id, activeRun, runner, List.of(), new RunWork(id, activeRun, plan, saved.inputs(), runner, saved.project(),
                    saved, store, gateway, savedRuns, limits, features));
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
        Map<UUID, ActiveRun> running = Map.copyOf(active);
        running.forEach((id, run) -> {
            // A workspace is saved first. One that is still starting has nothing new to save.
            if (machine(id).isPresent()) {
                run.requestStop();
            } else {
                run.shutDown();
            }
        });
        for (ActiveRun run : running.values()) {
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
            // A person who waits for their machine should not also wait for other people's runs.
            if (!work.isWorkspace()) {
                slots.acquire();
                hasSlot = true;
            }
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
