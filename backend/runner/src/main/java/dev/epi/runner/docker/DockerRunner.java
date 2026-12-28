package dev.epi.runner.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HealthCheck;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import dev.epi.runner.AgentRunner;
import dev.epi.runner.ContainerInfo;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.RunnerException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

/**
 * Runs containers on the Docker Engine of this computer.
 *
 * <p>Containers have no network, no extra privileges and no access to the
 * computer's files. They do share its kernel (on Linux), so this is for
 * projects that you trust.
 */
public final class DockerRunner extends AgentRunner implements Closeable {

    static final String INSTALLATION_LABEL = "dev.epi.installation";
    static final String RUN_LABEL = "dev.epi.run";

    private static final String AGENT = "/epi/agent";
    /** Not a user that images define, so it owns nothing except what Epi creates for it. */
    private static final int USER = 10001;
    private static final long MAX_PROCESSES = 1024;
    private static final Duration START_TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_ERROR = 4096;

    private final DockerClient docker;
    private final UUID installation;

    /** @param installation keeps this Epi's containers apart from those of another Epi on the same computer */
    public DockerRunner(UUID installation) {
        this.installation = installation;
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
            throw new RunnerException("Docker " + version + " can leak DNS lookups from closed networks "
                    + "(CVE-2024-29018). Update Docker to version 26 or later.");
        }
    }

    @Override
    public String create(ContainerSpec spec) {
        String architecture = architectureOf(spec.image());
        HostConfig host = HostConfig.newHostConfig()
                .withNetworkMode("none")
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges"))
                .withPrivileged(false)
                .withPidsLimit(MAX_PROCESSES)
                .withNanoCPUs((long) (spec.cpu() * 1_000_000_000L))
                .withMemory(spec.memoryBytes())
                .withMemorySwap(spec.memoryBytes())
                .withInit(true)
                .withAutoRemove(true)
                .withLogConfig(new LogConfig(LogConfig.LoggingType.JSON_FILE, Map.of("max-size", "1m", "max-file", "1")));

        String id = attempt("create the container", () -> docker.createContainerCmd(spec.image())
                .withName("epi-" + spec.runId())
                .withLabels(Map.of(INSTALLATION_LABEL, installation.toString(), RUN_LABEL, spec.runId().toString()))
                .withHostConfig(host)
                .withUser(USER + ":" + USER)
                .withWorkingDir("/workspace")
                .withEnv("HOME=/home/epi")
                .withHealthcheck(new HealthCheck().withTest(List.of("NONE")))
                .withEntrypoint(AGENT, "serve", "-max-lifetime", spec.maxLifetime().toSeconds() + "s")
                .withCmd(List.of())
                .exec()
                .getId());
        attempt("prepare the container", () -> docker.copyArchiveToContainerCmd(id)
                .withRemotePath("/")
                .withTarInputStream(new ByteArrayInputStream(containerFiles(architecture)))
                .exec());
        attempt("start the container", () -> docker.startContainerCmd(id).exec());
        waitForAgent(id);
        return id;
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
    private static byte[] containerFiles(String architecture) {
        var bytes = new ByteArrayOutputStream();
        try (InputStream agent = DockerRunner.class.getResourceAsStream("/epi-agent/" + architecture);
                var tar = new TarArchiveOutputStream(bytes)) {
            if (agent == null) {
                throw new RunnerException("Images for " + architecture + " are not supported");
            }
            byte[] program = agent.readAllBytes();
            addEntry(tar, "epi/", 0, 0755, new byte[0]);
            addEntry(tar, "epi/agent", 0, 0755, program);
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

    @Override
    public void pause(String id) {
        attempt("pause the container", () -> docker.pauseContainerCmd(id).exec());
    }

    @Override
    public void resume(String id) {
        attempt("resume the container", () -> docker.unpauseContainerCmd(id).exec());
    }

    @Override
    public void destroy(String id) {
        attempt("destroy the container", () -> {
            try {
                return docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException alreadyGone) {
                return null;
            } catch (ConflictException beingRemoved) {
                return null; // it ended by itself, and Docker is already removing it
            }
        });
    }

    @Override
    public List<ContainerInfo> list() {
        List<Container> containers = attempt("list the containers", () -> docker.listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(Map.of(INSTALLATION_LABEL, installation.toString()))
                .exec());
        List<ContainerInfo> result = new ArrayList<>();
        for (Container container : containers) {
            result.add(new ContainerInfo(container.getId(), UUID.fromString(container.getLabels().get(RUN_LABEL))));
        }
        return result;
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
