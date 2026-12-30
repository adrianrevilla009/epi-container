package dev.epi.controlplane;

import dev.epi.controlplane.SavedRuns.SavedRun;
import dev.epi.runner.Command;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.ExecResult;
import dev.epi.runner.ImageBuild;
import dev.epi.runner.Runner;
import dev.epi.runner.RunnerException;
import dev.epi.schema.DevContainer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/** The work of one run in one container, from its image to its results. */
final class RunWork {

    /** The container's own end comes a little after the backend's, which can still collect a reason. */
    private static final Duration SELF_DESTRUCT_MARGIN = Duration.ofMinutes(1);

    /** How long a machine for a person can live at all. It is saved before that. */
    private static final Duration WORKSPACE_LIFETIME = Duration.ofDays(7);
    private static final Duration WORKSPACE_SAVE_MARGIN = Duration.ofMinutes(15);

    private final UUID id;
    private final ActiveRun run;
    private final RunPlan plan;
    private final Map<String, String> inputs;
    private final Runner runner;
    private final Path project;
    private final SavedRun saved;

    private final RunStore store;
    private final Gateway gateway;
    private final SavedRuns savedRuns;
    private final EpiProperties.Limits limits;
    private final Features features;
    private final RunLog output;

    private volatile String container;
    private Changes changes;
    private Duration paused = Duration.ZERO;
    private boolean stepsStarted;

    /** Set if this run is a workspace that a person works in, and not a workflow. */
    private WorkspaceSession session;
    private WorkspaceStore workspaces;

    /** Where the files for the image are read from. */
    private Path imageFiles;
    /** Takes the project folder once the setup has succeeded; or null. */
    private FolderKeeper keeper;

    /** @param saved where to continue, or null for a new run */
    RunWork(UUID id, ActiveRun run, RunPlan plan, Map<String, String> inputs, Runner runner, Path project, SavedRun saved,
            RunStore store, Gateway gateway, SavedRuns savedRuns, EpiProperties.Limits limits,
            Features features) {
        this.id = id;
        this.run = run;
        this.plan = plan;
        this.inputs = inputs;
        this.runner = runner;
        this.project = project;
        this.saved = saved;
        this.store = store;
        this.gateway = gateway;
        this.savedRuns = savedRuns;
        this.limits = limits;
        this.features = features;
        this.output = new RunLog(store, id, limits.maxLogSize().toBytes());
        this.imageFiles = project;
    }

    interface FolderKeeper {
        void keep(WorkspaceStore.Save folder) throws IOException;
    }

    /**
     * Takes the image from the files of the commit that was checked, and not from the project folder. What is in there
     * can have been changed since, by the machine too, and it has a git history that is never the same twice.
     */
    void buildImageFrom(Path files) {
        this.imageFiles = files;
    }

    void keepFolder(FolderKeeper keeper) {
        this.keeper = keeper;
    }

    void workIn(WorkspaceSession session, WorkspaceStore workspaces) {
        this.session = session;
        this.workspaces = workspaces;
    }

    boolean isWorkspace() {
        return session != null;
    }

    WorkspaceSession session() {
        return session;
    }

    String container() {
        return container;
    }

    /** Whether a failure would only cost the new container, because the saved run is still as it was. */
    boolean canStillGoBack() {
        return saved != null && !stepsStarted;
    }

    void note(String message) {
        output.note(message);
    }

    /** @return false if the run was saved, to be continued in another container */
    boolean carryOut() throws InterruptedException {
        if (session != null) {
            holdWorkspace();
            return true;
        }
        Duration time = saved == null ? plan.resources().maxDuration() : saved.remaining();
        setExpiry(time);

        advance(RunState.PROVISIONING);
        plan.container().warnings().forEach(warning -> output.note("Warning: " + warning));
        createContainer(time);

        advance(RunState.PREPARING);
        runner.upload(container, saved == null ? project : saved.workspace());
        if (plan.branch() != null) {
            long limit = limits.maxResultSize().toBytes();
            changes = saved == null
                    ? Changes.start(runner, container, limit)
                    : new Changes(runner, container, limit, saved.startCommit());
        }
        String problem = null;
        for (Task task : plan.setup()) {
            problem = problem == null ? carryOut(task, task.title()) : problem;
        }
        if (problem != null && saved != null) {
            throw new RunnerException("The setup failed in the new container: " + problem);
        }

        advance(RunState.RUNNING);
        stepsStarted = true;
        store.setWaitingFor(id, null);
        savedRuns.forget(id);
        int first = saved == null ? 0 : saved.nextStep();
        for (int i = first; i < plan.steps().size() && problem == null; i++) {
            Task step = plan.steps().get(i);
            if (run.takePauseRequest() && !pause("You asked for this pause", i)) {
                return false;
            }
            if (step.waitFor() == null) {
                problem = carryOut(step, "Step " + (i + 1) + " of " + plan.steps().size());
            } else if (!pause(step.waitFor(), i + 1)) {
                return false;
            }
        }
        if (problem == null && run.takePauseRequest() && !pause("You asked for this pause", plan.steps().size())) {
            return false;
        }
        if (plan.beforeCollect() != null) {
            // Best effort: its failure is in the log, but does not change how the run ended.
            carryOut(plan.beforeCollect(), plan.beforeCollect().title());
        }

        advance(RunState.COLLECTING);
        byte[] patch = changes == null ? null : changes.patch();
        byte[] files = plan.keepFiles().isEmpty() ? null : collect();
        if (patch != null || files != null) {
            store.saveResults(id, files, patch);
        }
        if (keeper != null && problem == null) {
            try {
                keeper.keep(file -> runner.saveWorkspace(container, limits.maxSavedSize().toBytes(), file));
            } catch (IOException e) {
                throw new RunnerException("Could not store the project folder", e);
            }
            output.note("The project folder is ready for new workspaces");
        }
        store.setOutcome(id, problem == null ? Outcome.SUCCEEDED : Outcome.FAILED, problem);
        return true;
    }

    /** Starts a machine for a person, waits until it is no longer used, and saves its project folder. */
    private void holdWorkspace() throws InterruptedException {
        advance(RunState.PROVISIONING);
        plan.container().warnings().forEach(warning -> output.note("Warning: " + warning));
        if (plan.root()) {
            output.note("This machine has root and Docker: what runs in it can take control of the computer it is on");
        }
        Duration lifetime = runner.longestLifetime().filter(limit -> limit.compareTo(WORKSPACE_LIFETIME) < 0)
                .orElse(WORKSPACE_LIFETIME);
        // Early enough to save the project folder before the place takes the machine away.
        Instant end = Instant.now().plus(lifetime).minus(WORKSPACE_SAVE_MARGIN);
        createContainer(lifetime);

        advance(RunState.PREPARING);
        runner.upload(container, project);
        // A failed setup doesn't end the machine, so that the person can look and repair it.
        for (Task task : plan.setup()) {
            String problem = carryOut(task, task.title());
            if (problem != null) {
                output.note("The setup did not finish: " + problem);
                break;
            }
        }
        session.used();
        advance(RunState.RUNNING);
        output.note("Ready. It stops after " + describe(session.idleLimit) + " without use");

        Duration pace = Duration.ofMillis(Math.clamp(session.idleLimit.toMillis() / 5, 500, 10_000));
        int silent = 0;
        while (true) {
            boolean asked = run.awaitStop(pace);
            run.failIfCancelled();
            boolean idle = false;
            if (!asked && session.unused().compareTo(session.idleLimit) >= 0) {
                try {
                    idle = runner.idleTerminals(container).compareTo(session.idleLimit) >= 0;
                    silent = 0;
                } catch (RunnerException e) {
                    if (++silent >= 5) {
                        throw new RunnerException("The machine stopped answering", e);
                    }
                }
            }
            boolean old = Instant.now().isAfter(end);
            if (asked || idle || old) {
                output.note(asked ? "Stopping" : idle ? "Stopping, because it is not in use" : "Stopping, because it is too old");
                // Before saving, so that what it writes to the project folder is kept.
                if (plan.beforeCollect() != null) {
                    String problem = carryOut(plan.beforeCollect(), plan.beforeCollect().title());
                    if (problem != null) {
                        output.note("Before the machine stops: " + problem);
                    }
                }
                if (save()) {
                    break;
                }
                session.used(); // so that the next attempt is not at once
            }
        }
        advance(RunState.COLLECTING);
        store.setOutcome(id, Outcome.SUCCEEDED, null);
    }

    /** @return false if the project folder could not be saved. The machine must then stay, or its work is lost */
    private boolean save() {
        try {
            workspaces.save(session.workspace,
                    file -> runner.saveWorkspace(container, limits.maxSavedSize().toBytes(), file));
            output.note("The project folder is saved");
            return true;
        } catch (IOException | RunnerException e) {
            run.failIfCancelled();
            output.note("The project folder could not be saved, so the machine stays: " + e.getMessage());
            return false;
        }
    }

    private static String describe(Duration time) {
        return time.toMinutes() < 1 ? time.toSeconds() + " seconds"
                : time.toMinutes() < 120 ? time.toMinutes() + " minutes" : time.toHours() + " hours";
    }

    private void createContainer(Duration time) {
        Gateway.Access access = gateway.open(id, plan.requests(), plan.ai());
        String image = plan.container().image();
        if (image == null || !plan.container().features().isEmpty() || !plan.tools().isEmpty() || plan.root()) {
            image = buildImage(access);
        }
        output.note("Creating a container from " + image);
        Map<String, String> environment = new HashMap<>(plan.environment());
        // The project's own plugins stay, and its own configuration of OpenCode wins, unless it uses Epi's AI route.
        AiPrograms.forSkills(plan.ai().skills()).forEach((name, value) -> environment.merge(name, value,
                (projects, epis) -> name.equals(AiPrograms.CLAUDE_PLUGINS) ? projects + ":" + epis : projects));
        environment.putAll(access.environment());
        Map<String, byte[]> files = new HashMap<>(access.files());
        files.putAll(plan.ai().skills().files());
        container = runner.create(new ContainerSpec(id, image, plan.resources().cpu(), plan.resources().memoryBytes(),
                time.plus(limits.keepPaused()).plus(SELF_DESTRUCT_MARGIN),
                access.proxy() != null, environment, files, plan.root()));
    }

    /**
     * Saves the workspace, freezes the container and waits for a person. Pauses only happen between
     * steps, where no command of the workflow is running that a new container could not continue.
     *
     * @return false if the wait took so long that the run should go on in another container later
     */
    private boolean pause(String waitingFor, int nextStep) throws InterruptedException {
        output.note("Paused: " + waitingFor);
        if (changes != null) {
            // So that the person can read what they are asked about.
            store.saveResults(id, null, changes.patch());
        }
        Duration remaining = run.remaining();
        boolean isSaved = save(nextStep, remaining);
        store.setWaitingFor(id, waitingFor);
        run.beginPause();
        advance(RunState.PAUSED);
        run.setExpiry(Instant.MAX);
        runner.pause(container);

        Instant start = Instant.now();
        ActiveRun.Wake wake = run.waitForPerson(limits.keepPaused().minus(paused));
        if (wake != ActiveRun.Wake.RESUMED) {
            if (!isSaved) {
                throw new RunnerException("The paused run could not be saved, so it had to end");
            }
            output.note("The container is destroyed. The run continues in a new one when you resume it");
            return false;
        }
        paused = paused.plus(Duration.between(start, Instant.now()));
        runner.resume(container);
        setExpiry(remaining);
        store.setWaitingFor(id, null);
        savedRuns.forget(id);
        advance(RunState.RUNNING);
        output.note("Resumed");
        return true;
    }

    private boolean save(int nextStep, Duration remaining) {
        Path workspace = null;
        try {
            workspace = Files.createTempFile("epi-workspace-", ".tar.gz");
            runner.saveWorkspace(container, limits.maxSavedSize().toBytes(), workspace);
            savedRuns.save(id, project, workspace, inputs, nextStep, changes == null ? null : changes.startCommit(), remaining);
            return true;
        } catch (IOException | RunnerException e) {
            run.failIfCancelled();
            output.note("The workspace could not be saved, so the run ends if you do not resume it within "
                    + limits.keepPaused().toMinutes() + " minutes: " + e.getMessage());
            return false;
        } finally {
            if (workspace != null) {
                RunService.delete(workspace);
            }
        }
    }

    private void setExpiry(Duration time) {
        Instant end = Instant.now().plus(time);
        run.setExpiry(end);
        store.setExpiry(id, end);
    }

    private void advance(RunState next) {
        run.failIfCancelled();
        store.transition(id, next, null);
    }

    private String buildImage(Gateway.Access access) {
        DevContainer.Build build = plan.container().build();
        Path context = null;
        try {
            context = Files.createTempFile("epi-image-", ".tar");
            // With an image and features, the build gets nothing of the project but the features.
            String files = build == null ? "" : ProjectArchive.copyFolder(imageFiles, build.context(), context);
            String dockerfile = build == null ? null : build.dockerfile();
            String target = build == null ? null : build.target();
            String added = "";
            if (!plan.container().features().isEmpty() || !plan.tools().isEmpty() || plan.root()) {
                if (!plan.container().features().isEmpty()) {
                    output.note("Fetching the features");
                }
                if (!plan.tools().isEmpty()) {
                    output.note("Tools: " + String.join(", ", plan.tools().stream().map(Tools.Installed::title).toList()));
                }
                Features.Added features = this.features.add(plan.container().features(), context, imageFiles,
                        plan.container().image(), dockerfile, target, plan.root(), plan.tools());
                dockerfile = features.dockerfile();
                target = null;
                added = features.hash();
            }
            // The same settings and files always give the same image, so it needs to be built only once.
            byte[] everything = (plan.container().image() + " " + build + files + added).getBytes(StandardCharsets.UTF_8);
            String key = HexFormat.of().formatHex(ProjectArchive.sha256().digest(everything));
            output.note("Preparing the image from " + (build == null ? plan.container().image() : build.dockerfile()));
            return runner.build(new ImageBuild(id, key, context, dockerfile, target,
                    build == null ? Map.of() : build.arguments(), access.proxy(), plan.resources().cpu(),
                    plan.resources().memoryBytes(),
                    // A workspace's time starts when its machine does, so until then it has no end.
                    session == null ? run.remaining() : limits.maxDuration(), plan.root()), output::output);
        } catch (IOException e) {
            throw new RunnerException("Could not prepare the image", e);
        } finally {
            if (context != null) {
                RunService.delete(context);
            }
        }
    }

    /** @return why the task failed, or null if it succeeded */
    private String carryOut(Task task, String name) {
        Duration remaining = run.remaining();
        Duration timeout = task.timeout() != null && task.timeout().compareTo(remaining) < 0 ? task.timeout() : remaining;
        output.note(name + (name.equals(task.title()) ? "" : ": " + task.title()));
        boolean namesAModel = task.agent() != null && task.agent().model() != null;
        var command = new Command(task.command(), namesAModel
                ? gateway.aiPrograms(new Gateway.Ai(task.agent().model(), plan.ai().localOnly())) : Map.of(), timeout);
        ExecResult result;
        if (task.agent() != null) {
            var readable = new AiOutput(output::output);
            result = runner.exec(container, command, readable);
            readable.finish();
        } else {
            result = runner.exec(container, command, output::output);
        }
        if (result.succeeded()) {
            return null;
        }
        String problem = name + (result.timedOut()
                ? " took longer than " + timeout.toSeconds() + " seconds"
                : " ended with exit code " + result.exitCode());
        output.note(problem);
        return problem;
    }

    private byte[] collect() {
        Path results = null;
        try {
            results = Files.createTempFile("epi-results-", ".tar.gz");
            runner.download(container, plan.keepFiles(), limits.maxResultSize().toBytes(), results);
            return Files.readAllBytes(results);
        } catch (IOException e) {
            throw new RunnerException("Could not store the results", e);
        } finally {
            if (results != null) {
                RunService.delete(results);
            }
        }
    }
}
