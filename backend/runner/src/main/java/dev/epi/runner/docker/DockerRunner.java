package dev.epi.runner.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.BuildResponseItem;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HealthCheck;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import dev.epi.runner.AgentRunner;
import dev.epi.runner.Connection;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.ImageBuild;
import dev.epi.runner.OutputListener;
import dev.epi.runner.QueueInputStream;
import dev.epi.runner.RunnerException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs containers on the Docker Engine of this computer.
 *
 * <p>Containers have no extra privileges and no access to the computer's files.
 * They have no network, or one of their own with only the gateway in it. They do share its kernel (on Linux), so this is for
 * projects that you trust.
 */
public final class DockerRunner extends AgentRunner implements Closeable {

    static final String INSTALLATION_LABEL = "dev.epi.installation";
    static final String RUN_LABEL = "dev.epi.run";

    private static final Logger log = LoggerFactory.getLogger(DockerRunner.class);
    private static final String AGENT = "/epi/agent";
    /** Not a user that images define, so it owns nothing except what Epi creates for it. */
    private static final int USER = 10001;
    private static final long MAX_PROCESSES = 1024;
    private static final Duration START_TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_ERROR = 4096;

    private final DockerClient docker;
    private final UUID installation;
    private final Map<String, String> gateway;

    /**
     * @param installation keeps this Epi's containers apart from those of another Epi on the same computer
     * @param gateway the containers that make up the gateway, and the host name of each in a run's network
     */
    public DockerRunner(UUID installation, Map<String, String> gateway) {
        this.installation = installation;
        this.gateway = Map.copyOf(gateway);
        var config = DefaultDockerClientConfig.createDefaultConfigBuilder().build();
        var http = new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .connectionTimeout(Duration.ofSeconds(10))
                .build();
        this.docker = DockerClientImpl.getInstance(config, http);
    }

    @Override
    public String name() {
        return "local";
    }

    /** @throws RunnerException if Docker isn't running or is a version with a known isolation flaw */
    public void checkEngine() {
        String version = attempt("reach Docker. Is it running?", () -> docker.versionCmd().exec().getVersion());
        if (!DockerVersion.isSafe(version)) {
            throw new RunnerException("Docker " + version + " can't close a network completely. "
                    + "Update Docker to version " + DockerVersion.OLDEST + " or later.");
        }
    }

    @Override
    public String build(ImageBuild build, OutputListener output) {
        String image = "epi-image:" + build.key();
        try {
            docker.inspectImageCmd(image).exec();
            return image;
        } catch (NotFoundException notBuiltYet) {
            // build it below
        }
        // Docker's classic builder, because the newer one can't use a run's own network.
        try (InputStream context = Files.newInputStream(build.context()); var progress = new BuildProgress(output)) {
            var command = docker.buildImageCmd()
                    .withTarInputStream(context)
                    .withDockerfilePath(build.dockerfile())
                    .withTags(Set.of(image))
                    .withLabels(Map.of("dev.epi.image", "true"))
                    .withForcerm(true)
                    .withMemory(build.memoryBytes())
                    .withMemswap(build.memoryBytes())
                    .withNetworkMode(build.proxy() == null ? "none" : network(build.runId()));
            build.arguments().forEach(command::withBuildArg);
            if (build.target() != null) {
                command.withTarget(build.target());
            }
            if (build.proxy() != null) {
                // Docker keeps arguments with these names out of the image and its history.
                for (String name : List.of("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy")) {
                    command.withBuildArg(name, build.proxy());
                }
            }
            command.exec(progress);
            progress.awaitImageId(build.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            throw new RunnerException("Could not read the build context", e);
        } catch (DockerClientException | DockerException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new RunnerException("Interrupted", e);
            }
            throw new RunnerException("The image could not be built: " + e.getMessage(), e);
        }
        return image;
    }

    private static final class BuildProgress extends BuildImageResultCallback {

        private final OutputListener output;

        BuildProgress(OutputListener output) {
            this.output = output;
        }

        @Override
        public void onNext(BuildResponseItem item) {
            if (item.getStream() != null) {
                output.onOutput(OutputListener.Stream.STDOUT, item.getStream().getBytes(StandardCharsets.UTF_8));
            }
            super.onNext(item);
        }
    }

    @Override
    public String create(ContainerSpec spec) {
        String architecture = architectureOf(spec.image());
        HostConfig host = HostConfig.newHostConfig()
                .withNetworkMode(spec.usesGateway() ? network(spec.runId()) : "none")
                .withPidsLimit(spec.root() ? MAX_PROCESSES * 8 : MAX_PROCESSES)
                .withNanoCPUs((long) (spec.cpu() * 1_000_000_000L))
                .withMemory(spec.memoryBytes())
                .withMemorySwap(spec.memoryBytes())
                .withInit(true)
                .withAutoRemove(true)
                .withLogConfig(new LogConfig(LogConfig.LoggingType.JSON_FILE, Map.of("max-size", "1m", "max-file", "1")));

        if (spec.root()) {
            // Docker inside needs this. It takes away the wall between the container and this computer.
            host.withPrivileged(true);
        } else {
            host.withPrivileged(false).withCapDrop(Capability.ALL).withSecurityOpts(List.of("no-new-privileges"));
        }

        List<String> environment = new ArrayList<>(List.of("HOME=/home/epi"));
        spec.environment().forEach((name, value) -> environment.add(name + "=" + value));
        String id = attempt("create the container", () -> docker.createContainerCmd(spec.image())
                // For the inner Docker's images, which it can't store well in the container's own files.
                // The volume has no name, so it goes when the container does.
                .withVolumes(spec.root() ? new Volume[] {new Volume("/var/lib/docker")} : new Volume[0])
                .withName(nameOf(spec.runId()))
                .withLabels(labels(spec.runId()))
                .withHostConfig(host)
                .withUser(USER + ":" + USER)
                .withWorkingDir("/workspace")
                .withEnv(environment)
                .withHealthcheck(new HealthCheck().withTest(List.of("NONE")))
                .withEntrypoint(AGENT, "serve", "-max-lifetime", spec.maxLifetime().toSeconds() + "s")
                .withCmd(List.of())
                .exec()
                .getId());
        attempt("prepare the container", () -> docker.copyArchiveToContainerCmd(id)
                .withRemotePath("/")
                .withTarInputStream(new ByteArrayInputStream(containerFiles(architecture, spec.files())))
                .exec());
        attempt("start the container", () -> docker.startContainerCmd(id).exec());
        waitForAgent(id);
        return id;
    }

    private static String nameOf(UUID run) {
        return "epi-" + run;
    }

    private Map<String, String> labels(UUID run) {
        return Map.of(INSTALLATION_LABEL, installation.toString(), RUN_LABEL, run.toString());
    }

    /**
     * Each run gets a network of its own, so runs can't reach each other. "internal" means that it has no
     * way out, and "isolated" that this computer's own services can't be reached through it either.
     * If the run built an image, its network already exists.
     */
    private String network(UUID run) {
        List<Network> existing = networks(run);
        if (!existing.isEmpty()) {
            return existing.getFirst().getId();
        }
        if (gateway.isEmpty()) {
            throw new RunnerException("This backend runs without a gateway, so containers can't have a network");
        }
        String network = attempt("create the network", () -> docker.createNetworkCmd()
                .withName(nameOf(run))
                .withLabels(labels(run))
                .withInternal(true)
                .withOptions(Map.of("com.docker.network.bridge.gateway_mode_ipv4", "isolated"))
                .exec()
                .getId());
        gateway.forEach((container, host) -> attempt("connect the gateway", () -> docker.connectToNetworkCmd()
                .withNetworkId(network)
                .withContainerId(container)
                .withContainerNetwork(new ContainerNetwork().withAliases(host))
                .exec()));
        return network;
    }

    private String architectureOf(String image) {
        try {
            return docker.inspectImageCmd(image).exec().getArch();
        } catch (NotFoundException missing) {
            attempt("download the image " + image, () -> {
                try {
                    return docker.pullImageCmd(image).start().awaitCompletion();
                } catch (InterruptedException e) {
                    throw interrupted(e);
                }
            });
            return attempt("read the image " + image, () -> docker.inspectImageCmd(image).exec().getArch());
        }
    }

    /** The agent, owned by root so that project code can't replace it, and directories that project code can use. */
    private static byte[] containerFiles(String architecture, Map<String, byte[]> files) {
        var bytes = new ByteArrayOutputStream();
        try (InputStream agent = DockerRunner.class.getResourceAsStream("/epi-agent/" + architecture);
                var tar = new TarArchiveOutputStream(bytes)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            if (agent == null) {
                throw new RunnerException("Images for " + architecture + " are not supported");
            }
            byte[] program = agent.readAllBytes();
            addEntry(tar, "epi/", 0, 0755, new byte[0]);
            addEntry(tar, "epi/agent", 0, 0755, program);
            String directory = ContainerSpec.FILES.substring(1);
            addEntry(tar, directory, 0, 0755, new byte[0]);
            Set<String> folders = new HashSet<>();
            for (var file : new TreeMap<>(files).entrySet()) {
                for (int slash = file.getKey().indexOf('/'); slash > 0; slash = file.getKey().indexOf('/', slash + 1)) {
                    String folder = file.getKey().substring(0, slash + 1);
                    if (folders.add(folder)) {
                        addEntry(tar, directory + folder, 0, 0755, new byte[0]);
                    }
                }
                boolean isScript = file.getValue().length > 1 && file.getValue()[0] == '#' && file.getValue()[1] == '!';
                addEntry(tar, directory + file.getKey(), 0, isScript ? 0755 : 0644, file.getValue());
            }
            addEntry(tar, "home/epi/", USER, 0755, new byte[0]);
            addEntry(tar, "workspace/", USER, 0755, new byte[0]);
        } catch (IOException e) {
            throw new RunnerException("Could not prepare the agent", e);
        }
        return bytes.toByteArray();
    }

    private static void addEntry(TarArchiveOutputStream tar, String name, int owner, int mode, byte[] content)
            throws IOException {
        var entry = new TarArchiveEntry(name);
        entry.setIds(owner, owner);
        entry.setMode(mode);
        entry.setSize(content.length);
        tar.putArchiveEntry(entry);
        tar.write(content);
        tar.closeArchiveEntry();
    }

    private void waitForAgent(String id) {
        long deadline = System.nanoTime() + START_TIMEOUT.toNanos();
        while (true) {
            try {
                var request = new AgentRequest("GET", "/v1/health", InputStream.nullInputStream(), 0);
                call(id, request, OutputStream.nullOutputStream(), Duration.ofSeconds(5));
                return;
            } catch (RunnerException e) {
                if (System.nanoTime() > deadline) {
                    throw new RunnerException("The container did not become ready", e);
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw interrupted(e);
            }
        }
    }

    /** The container has no network, so the request goes through a "docker exec" of the agent's own client. */
    @Override
    protected void call(String id, AgentRequest request, OutputStream answer, Duration timeout) {
        String exec = attempt("reach the container", () -> docker.execCreateCmd(id)
                .withCmd(AGENT, "call", "-body-length", Long.toString(request.bodyLength()),
                        request.method(), request.path())
                .withAttachStdin(true)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec()
                .getId());
        var frames = new AnswerFrames(answer);
        try (frames) {
            docker.execStartCmd(exec).withStdIn(request.body()).exec(frames);
            if (!frames.awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RunnerException("The container did not answer within " + timeout.toSeconds() + " seconds");
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        } catch (IOException e) {
            throw new RunnerException("Lost the connection to the container", e);
        } catch (RunnerException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RunnerException("The container's answer could not be read: " + e.getMessage(), e);
        }
        Long code = attempt("read the container's answer", () -> docker.inspectExecCmd(exec).exec().getExitCodeLong());
        if (code == null || code != 0) {
            throw new RunnerException("The container could not do this: " + frames.error());
        }
    }

    private static final class AnswerFrames extends ResultCallback.Adapter<Frame> {

        private final OutputStream answer;
        private final ByteArrayOutputStream error = new ByteArrayOutputStream();

        AnswerFrames(OutputStream answer) {
            this.answer = answer;
        }

        @Override
        public void onNext(Frame frame) {
            byte[] data = frame.getPayload();
            if (frame.getStreamType() == StreamType.STDERR) {
                error.write(data, 0, Math.min(data.length, MAX_ERROR - error.size()));
                return;
            }
            try {
                answer.write(data);
            } catch (IOException | RuntimeException e) {
                onError(e);
            }
        }

        String error() {
            return error.toString(StandardCharsets.UTF_8).strip();
        }
    }

    /** Like {@link #call}, through a "docker exec" of the agent, which stays open. */
    @Override
    public Connection connect(String id, List<String> agentArguments, Connection.Listener listener) {
        List<String> command = new ArrayList<>(List.of(AGENT));
        command.addAll(agentArguments);
        String exec = attempt("reach the container", () -> docker.execCreateCmd(id)
                .withCmd(command.toArray(String[]::new))
                .withAttachStdin(true)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec()
                .getId());
        var input = new QueueInputStream();
        var frames = new ResultCallback.Adapter<Frame>() {
            private final AtomicBoolean over = new AtomicBoolean();

            @Override
            public void onNext(Frame frame) {
                if (frame.getStreamType() == StreamType.STDERR) {
                    log.debug("{}: {}", agentArguments, new String(frame.getPayload(), StandardCharsets.UTF_8).strip());
                } else {
                    listener.received(frame.getPayload());
                }
            }

            @Override
            public void onComplete() {
                super.onComplete();
                end();
            }

            @Override
            public void onError(Throwable problem) {
                super.onError(problem);
                end();
            }

            private void end() {
                if (over.compareAndSet(false, true)) {
                    input.close();
                    listener.ended();
                }
            }
        };
        attempt("reach the container", () -> docker.execStartCmd(exec).withStdIn(input).exec(frames));
        return new Connection() {
            @Override
            public void send(byte[] data) {
                input.add(data);
            }

            @Override
            public void close() {
                input.close(); // the program in the container sees the end of its input
                try {
                    if (!frames.awaitCompletion(2, TimeUnit.SECONDS)) {
                        frames.close();
                        frames.end();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException | RuntimeException e) {
                    // Also when the program ended by itself in the middle, which waiting for it would throw again.
                    // Whoever reads has seen the end already, and must not get another error for it here.
                    log.debug("A connection did not end well", e);
                }
            }
        };
    }

    @Override
    public void pause(String id) {
        attempt("pause the container", () -> docker.pauseContainerCmd(id).exec());
    }

    @Override
    public void resume(String id) {
        attempt("resume the container", () -> docker.unpauseContainerCmd(id).exec());
    }

    @Override
    public Optional<String> find(UUID run) {
        return containers(run).stream().map(Container::getId).findFirst();
    }

    @Override
    public void destroy(UUID run) {
        for (Container container : containers(run)) {
            attempt("destroy the container", () -> {
                try {
                    return docker.removeContainerCmd(container.getId()).withForce(true).withRemoveVolumes(true).exec();
                } catch (NotFoundException | ConflictException endedByItself) {
                    return null; // Docker has removed it, or is doing so now
                }
            });
        }
        for (Network network : networks(run)) {
            attempt("destroy the network", () -> {
                destroyNetwork(network.getId());
                return null;
            });
        }
    }

    private void destroyNetwork(String id) {
        try {
            docker.inspectNetworkCmd().withNetworkId(id).exec().getContainers().keySet().forEach(container -> {
                try {
                    docker.disconnectFromNetworkCmd().withNetworkId(id).withContainerId(container).withForce(true).exec();
                } catch (NotFoundException alreadyGone) {
                    // the goal is reached
                }
            });
            docker.removeNetworkCmd(id).exec();
        } catch (NotFoundException alreadyGone) {
            // the goal is reached
        }
    }

    @Override
    public Set<UUID> list() {
        Set<UUID> runs = new HashSet<>();
        containers(null).forEach(container -> runs.add(UUID.fromString(container.getLabels().get(RUN_LABEL))));
        networks(null).forEach(network -> runs.add(UUID.fromString(network.getLabels().get(RUN_LABEL))));
        return runs;
    }

    /** @param run null for all runs */
    private List<Container> containers(UUID run) {
        return attempt("list the containers", () -> docker.listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(filter(run))
                .exec());
    }

    /** @param run null for all runs */
    private List<Network> networks(UUID run) {
        return attempt("list the networks", () -> docker.listNetworksCmd()
                .withFilter("label", filter(run))
                .exec());
    }

    private List<String> filter(UUID run) {
        String ours = INSTALLATION_LABEL + "=" + installation;
        return run == null ? List.of(ours) : List.of(ours, RUN_LABEL + "=" + run);
    }

    @Override
    public void close() throws IOException {
        docker.close();
    }

    private static <T> T attempt(String action, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (RunnerException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RunnerException("Could not " + action + " (" + e.getMessage() + ")", e);
        }
    }

    private static RunnerException interrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        return new RunnerException("Interrupted", e);
    }
}
