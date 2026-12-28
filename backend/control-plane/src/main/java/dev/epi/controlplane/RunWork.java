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
    private final RunLog output;

    private String container;
    private Changes changes;
    private Duration paused = Duration.ZERO;
    private boolean stepsStarted;

    /** @param saved where to continue, or null for a new run */
    RunWork(UUID id, ActiveRun run, RunPlan plan, Map<String, String> inputs, Runner runner, Path project, SavedRun saved,
            RunStore store, Gateway gateway, SavedRuns savedRuns, EpiProperties.Limits limits) {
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
        this.output = new RunLog(store, id, limits.maxLogSize().toBytes());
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
        store.setOutcome(id, problem == null ? Outcome.SUCCEEDED : Outcome.FAILED, problem);
        return true;
    }

    private void createContainer(Duration time) {
        Gateway.Access access = gateway.open(id, plan.requests());
        String image = plan.container().image();
        if (image == null) {
            image = buildImage(access);
        }
        output.note("Creating a container from " + image);
        Map<String, String> environment = new HashMap<>(plan.environment());
        environment.putAll(access.environment());
        container = runner.create(new ContainerSpec(id, image, plan.resources().cpu(), plan.resources().memoryBytes(),
                time.plus(limits.keepPaused()).plus(SELF_DESTRUCT_MARGIN),
                access.proxy() != null, environment, access.files()));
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
            String files = ProjectArchive.copyFolder(project, build.context(), context);
            // The same settings and files always give the same image, so it needs to be built only once.
            byte[] everything = (build + files).getBytes(StandardCharsets.UTF_8);
            String key = HexFormat.of().formatHex(ProjectArchive.sha256().digest(everything));
            output.note("Preparing the image from " + build.dockerfile());
            return runner.build(new ImageBuild(id, key, context, build.dockerfile(), build.target(), build.arguments(),
                    access.proxy(), plan.resources().cpu(), plan.resources().memoryBytes(), run.remaining()), output::output);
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
        var command = new Command(task.command(), Map.of(), timeout);
        ExecResult result;
        if (task.ai()) {
            var readable = new AiOutput(output::output, dollars -> store.addAiCost(id, dollars));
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
