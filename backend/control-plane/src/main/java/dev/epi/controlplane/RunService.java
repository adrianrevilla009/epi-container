package dev.epi.controlplane;

import dev.epi.runner.Command;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.ExecResult;
import dev.epi.runner.ImageBuild;
import dev.epi.runner.Runner;
import dev.epi.runner.RunnerException;
import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfigParser;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Carries out runs, each on its own thread, from request to destroyed container. */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);
    /** The container's own end comes a little after the backend's, which can still collect a reason. */
    private static final Duration SELF_DESTRUCT_MARGIN = Duration.ofMinutes(1);
    private static final Duration SHUTDOWN_PATIENCE = Duration.ofSeconds(10);

    private final RunStore store;
    private final Map<String, Runner> runners;
    private final EpiConfigParser parser;
    private final Approvals approvals;
    private final Gateway gateway;
    private final EpiProperties.Limits limits;
    private final Semaphore slots;
    /** Runs that a thread of this process takes care of. Cleanup leaves these alone until they expire. */
    private final Map<UUID, ActiveRun> active = new ConcurrentHashMap<>();

    private static final class ActiveRun {
        volatile boolean cancelled;
        volatile Instant expiresAt = Instant.MAX;
        private Thread thread;
        private boolean closing;

        synchronized void start(Thread worker) {
            thread = worker;
            thread.start();
        }

        synchronized void cancel() {
            cancelled = true;
            if (!closing) {
                thread.interrupt();
            }
        }

        /** From here on, the run only cleans up after itself, which a late cancel must not interrupt. */
        synchronized void close() {
            closing = true;
            Thread.interrupted();
        }

        boolean await(Duration time) throws InterruptedException {
            return thread.join(time);
        }
    }

    /** Ends a run early, on request. */
    private static final class CancelledException extends RuntimeException {}

    RunService(RunStore store, List<Runner> runners, EpiConfigParser parser, Approvals approvals, Gateway gateway,
            EpiProperties properties) {
        this.store = store;
        this.runners = runners.stream().collect(Collectors.toMap(Runner::name, Function.identity()));
        this.parser = parser;
        this.approvals = approvals;
        this.gateway = gateway;
        this.limits = properties.limits();
        this.slots = new Semaphore(limits.maxRunning(), true);
    }

    /**
     * Checks the request and starts the run in the background.
     *
     * @param source where the project comes from, such as its repository. Approvals belong to it
     * @param archive the project; this method takes over the file and deletes it
     */
    public Run start(String project, String source, String workflow, String runnerName, Map<String, String> inputs,
            Path archive) {
        boolean started = false;
        try {
            Runner runner = runners.get(runnerName);
            if (runner == null) {
                throw new BadRequestException("There is no runner '" + runnerName + "'. Available: "
                        + String.join(", ", runners.keySet()));
            }
            RunPlan plan = RunPlan.create(archive, workflow, inputs, parser, limits);
            approvals.check(source, plan.requests().describe());
            gateway.checkAvailable(plan.requests());

            UUID id = UUID.randomUUID();
            var activeRun = new ActiveRun();
            // Before the database knows the run, or cleanup could take it for an abandoned one.
            active.put(id, activeRun);
            Run run;
            try {
                run = store.create(id, project, source, workflow, runnerName, plan.branchFor(id, workflow));
            } catch (RuntimeException e) {
                active.remove(id);
                throw e;
            }
            activeRun.start(Thread.ofVirtual().name("run-" + id).unstarted(() -> {
                try {
                    carryOut(id, activeRun, plan, runner, archive);
                } finally {
                    delete(archive);
                    active.remove(id);
                }
            }));
            started = true;
            return run;
        } finally {
            if (!started) {
                delete(archive);
            }
        }
    }

    /** Asks a run to stop. Its container is destroyed shortly after. Does nothing if the run is already over. */
    public void cancel(UUID id) {
        ActiveRun run = active.get(id);
        if (run != null) {
            run.cancel();
        }
    }

    /** An orderly shutdown leaves no containers behind. After a crash, {@link Cleanup} does this. */
    @PreDestroy
    void cancelAll() throws InterruptedException {
        List<ActiveRun> running = List.copyOf(active.values());
        running.forEach(ActiveRun::cancel);
        for (ActiveRun run : running) {
            run.await(SHUTDOWN_PATIENCE);
        }
    }

    boolean isActive(UUID id) {
        return active.containsKey(id);
    }

    boolean isExpired(UUID id) {
        ActiveRun run = active.get(id);
        return run != null && Instant.now().isAfter(run.expiresAt);
    }

    Map<String, Runner> runners() {
        return runners;
    }

    private void carryOut(UUID id, ActiveRun run, RunPlan plan, Runner runner, Path archive) {
        var output = new RunLog(store, id, limits.maxLogSize().toBytes());
        boolean hasSlot = false;
        try {
            slots.acquire();
            hasSlot = true;
            work(id, run, plan, runner, archive, output);
        } catch (Exception e) {
            run.close();
            fail(id, run, e);
        } finally {
            run.close();
            finish(id, runner);
            if (hasSlot) {
                slots.release();
            }
        }
    }

    private void work(UUID id, ActiveRun run, RunPlan plan, Runner runner, Path archive, RunLog output) {
        Duration maxDuration = plan.resources().maxDuration();
        run.expiresAt = Instant.now().plus(maxDuration);
        store.setExpiry(id, run.expiresAt);
        plan.container().warnings().forEach(warning -> output.note("Warning: " + warning));

        advance(id, run, RunState.PROVISIONING);
        Gateway.Access access = gateway.open(id, plan.requests());
        String image = plan.container().image();
        if (image == null) {
            image = buildImage(id, run, plan, access, runner, archive, output);
        }
        output.note("Creating a container from " + image);
        Map<String, String> environment = new HashMap<>(plan.environment());
        environment.putAll(access.environment());
        String container = runner.create(new ContainerSpec(id, image, plan.resources().cpu(),
                plan.resources().memoryBytes(), maxDuration.plus(SELF_DESTRUCT_MARGIN),
                access.proxy() != null, environment, access.files()));

        advance(id, run, RunState.PREPARING);
        runner.upload(container, archive);
        Changes changes = plan.branch() == null ? null
                : new Changes(runner, container, limits.maxResultSize().toBytes());
        String problem = null;
        for (Task task : plan.setup()) {
            problem = problem == null ? carryOut(task, task.title(), run, runner, container, output) : problem;
        }

        advance(id, run, RunState.RUNNING);
        for (int i = 0; i < plan.steps().size() && problem == null; i++) {
            problem = carryOut(plan.steps().get(i), "Step " + (i + 1) + " of " + plan.steps().size(), run, runner,
                    container, output);
        }
        if (plan.beforeCollect() != null) {
            // Best effort: its failure is in the log, but does not change how the run ended.
            carryOut(plan.beforeCollect(), plan.beforeCollect().title(), run, runner, container, output);
        }

        advance(id, run, RunState.COLLECTING);
        byte[] patch = changes == null ? null : changes.patch();
        byte[] files = plan.keepFiles().isEmpty() ? null : collect(plan, runner, container);
        if (patch != null || files != null) {
            store.saveResults(id, files, patch);
        }
        store.setOutcome(id, problem == null ? Outcome.SUCCEEDED : Outcome.FAILED, problem);
    }

    private String buildImage(UUID id, ActiveRun run, RunPlan plan, Gateway.Access access, Runner runner, Path archive,
            RunLog output) {
        DevContainer.Build build = plan.container().build();
        Path context = null;
        try {
            context = Files.createTempFile("epi-image-", ".tar");
            String files = ProjectArchive.copyFolder(archive, build.context(), context);
            // The same settings and files always give the same image, so it needs to be built only once.
            byte[] everything = (build + files).getBytes(StandardCharsets.UTF_8);
            String key = HexFormat.of().formatHex(ProjectArchive.sha256().digest(everything));
            output.note("Preparing the image from " + build.dockerfile());
            return runner.build(new ImageBuild(id, key, context, build.dockerfile(), build.target(), build.arguments(),
                    access.proxy(), plan.resources().memoryBytes(), remaining(run)), output::output);
        } catch (IOException e) {
            throw new RunnerException("Could not prepare the image", e);
        } finally {
            if (context != null) {
                delete(context);
            }
        }
    }

    /** @return why the task failed, or null if it succeeded */
    private String carryOut(Task task, String name, ActiveRun run, Runner runner, String container, RunLog output) {
        Duration remaining = remaining(run);
        Duration timeout = task.timeout() != null && task.timeout().compareTo(remaining) < 0 ? task.timeout() : remaining;
        output.note(name + (name.equals(task.title()) ? "" : ": " + task.title()));
        var command = new Command(task.command(), Map.of(), timeout);
        ExecResult result;
        if (task.ai()) {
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

    private static Duration remaining(ActiveRun run) {
        return Duration.between(Instant.now(), run.expiresAt);
    }

    private byte[] collect(RunPlan plan, Runner runner, String container) {
        Path results = null;
        try {
            results = Files.createTempFile("epi-results-", ".tar.gz");
            runner.download(container, plan.keepFiles(), limits.maxResultSize().toBytes(), results);
            return Files.readAllBytes(results);
        } catch (IOException e) {
            throw new RunnerException("Could not store the results", e);
        } finally {
            if (results != null) {
                delete(results);
            }
        }
    }

    private void advance(UUID id, ActiveRun run, RunState next) {
        if (run.cancelled) {
            throw new CancelledException();
        }
        store.transition(id, next, null);
    }

    private void fail(UUID id, ActiveRun run, Exception cause) {
        try {
            String reason;
            if (run.cancelled) {
                reason = "Cancelled";
                store.setOutcome(id, Outcome.CANCELLED, reason);
            } else if (Instant.now().isAfter(run.expiresAt)) {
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

    private void finish(UUID id, Runner runner) {
        try {
            runner.destroy(id);
            store.transition(id, RunState.DESTROYED, null);
        } catch (RuntimeException e) {
            log.error("Could not finish run {}; cleanup will", id, e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Could not delete {}", file, e);
        }
    }
}
