package dev.epi.runner.aws;

import dev.epi.runner.AgentRunner;
import dev.epi.runner.Command;
import dev.epi.runner.Connection;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.ExecResult;
import dev.epi.runner.ImageBuild;
import dev.epi.runner.OutputListener;
import dev.epi.runner.RunnerException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.Architecture;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmImageResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.HookState;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmImageState;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmItem;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Runs containers as AWS Lambda MicroVMs. Each is a virtual machine of its own, so code that breaks
 * out of its container is still alone.
 *
 * <p>AWS builds an image, starts it once, and makes every MicroVM from a copy of that running
 * machine. What belongs to one run is therefore sent to the agent after the start.
 *
 * <p>MicroVMs can't have labels, so an object in the bucket says which one belongs to which run.
 */
public final class AwsRunner extends AgentRunner {

    static final int AGENT_PORT = 7070;

    private static final Logger log = LoggerFactory.getLogger(AwsRunner.class);
    private static final String AUTH_HEADER = "X-aws-proxy-auth";
    private static final String PORT_HEADER = "X-aws-proxy-port";
    /** AWS allows 60 minutes. */
    private static final int TOKEN_MINUTES = 60;
    private static final Duration TOKEN_USE = Duration.ofMinutes(50);
    /** AWS ends every MicroVM after 8 hours at most, pauses included. */
    private static final int MAX_SECONDS = 28_800;
    private static final Duration START_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration IMAGE_TIMEOUT = Duration.ofMinutes(30);
    /** A MicroVM that no run knows after this long was left behind by a crash. */
    private static final Duration UNKNOWN_FOR = Duration.ofMinutes(5);
    /** The agent answers a request for output within 15 seconds, even if there is none. */
    private static final Duration PAGE_TIMEOUT = Duration.ofSeconds(60);
    private static final int MAX_FAILURES = 5;
    private static final int MAX_ERROR = 4096;
    /** AWS's memory sizes in MiB. A MicroVM can use up to four times its size, and gets one CPU for each 2 GiB. */
    private static final List<Integer> SIZES = List.of(512, 1024, 2048, 4096, 8192);

    private final LambdaMicrovmsClient aws;
    private final S3Client files;
    private final CloudWatchLogsClient logs;
    private final AwsSettings settings;
    private final String prefix;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, Access> connections = new ConcurrentHashMap<>();

    /** Where a MicroVM is, and what lets this backend in. */
    private record Access(String endpoint, String token, Instant renewAt) {}

    /** @param installation keeps this Epi's containers apart from those of another Epi in the same account */
    public AwsRunner(LambdaMicrovmsClient aws, S3Client files, CloudWatchLogsClient logs, AwsSettings settings, UUID installation) {
        this.aws = aws;
        this.files = files;
        this.logs = logs;
        this.settings = settings;
        this.prefix = "epi-" + installation.toString().substring(0, 8) + "-";
    }

    @Override
    public String name() {
        return "aws";
    }

    @Override
    public Optional<Duration> longestLifetime() {
        return Optional.of(Duration.ofSeconds(MAX_SECONDS));
    }

    @Override
    public Optional<String> find(UUID run) {
        String id;
        try {
            id = attempt("find the run", () -> files.getObjectAsBytes(get -> get.bucket(settings.bucket()).key(objectOf(run))))
                    .asUtf8String();
        } catch (NotFound e) {
            return Optional.empty();
        }
        return id.isEmpty() || isGone(id) ? Optional.empty() : Optional.of(id);
    }

    @Override
    public boolean hasOwnDisks() {
        return true;
    }

    /** AWS passes WebSockets on to the agent, so a person's connection is one. */
    @Override
    public Connection connect(String id, List<String> agentArguments, Connection.Listener listener) {
        String path = switch (agentArguments.getFirst()) {
            case "ssh" -> "/v1/connect/ssh";
            case "attach" -> "/v1/connect/terminals/" + agentArguments.getLast();
            case "preview" -> "/v1/connect/preview/" + agentArguments.getLast();
            default -> throw new IllegalArgumentException("Unknown: " + agentArguments);
        };
        Access access = access(id);
        String endpoint = access.endpoint().contains("://") ? access.endpoint() : "https://" + access.endpoint();
        URI address = URI.create(endpoint.replaceFirst("^http", "ws") + path);
        return SocketConnection.open(http, address, List.of("lambda-microvms",
                "lambda-microvms.authentication." + access.token(), "lambda-microvms.port." + AGENT_PORT), listener);
    }

    @Override
    public String build(ImageBuild build, OutputListener output) {
        String connector = build.proxy() == null ? settings.closedConnector() : gatewayConnector();
        return image(build.key(), sizeFor(build.cpu(), build.memoryBytes()), connector, build.timeout(), output,
                build.root(), target -> ImageSource.write(build, agent(), target));
    }

    private interface Source {
        void write(Path target) throws IOException;
    }

    /** @return the ARN of an image that is ready to use */
    private String image(String key, int size, String connector, Duration timeout, OutputListener output, boolean root,
            Source source) {
        // The agent is part of the image, so a new version of it needs new images.
        String name = prefix + sha256((key + "\0" + size + "\0" + sha256(agent())).getBytes(StandardCharsets.UTF_8)).substring(0, 40);
        Optional<GetMicrovmImageResponse> existing = findImage(name);
        if (existing.isPresent() && isReady(existing.get())) {
            return existing.get().imageArn();
        }
        Instant start = Instant.now();
        if (existing.isEmpty() || !isInProgress(existing.get())) {
            existing.ifPresent(failed -> deleteImage(name));
            createImage(name, size, connector, root, source);
        }
        GetMicrovmImageResponse image = null;
        while (image == null || isInProgress(image)) {
            if (Instant.now().isAfter(start.plus(timeout))) {
                throw new RunnerException("AWS did not finish the image within " + timeout.toMinutes() + " minutes");
            }
            sleep(settings.pollInterval());
            image = findImage(name).orElse(null);
        }
        copyBuildLog(name, start, output);
        if (!isReady(image)) {
            throw new RunnerException("The image could not be built. AWS says: " + image.stateAsString());
        }
        return image.imageArn();
    }

    private void createImage(String name, int size, String connector, boolean root, Source source) {
        String object = "images/" + name + ".zip";
        Path archive = null;
        try {
            archive = Files.createTempFile("epi-image-", ".zip");
            source.write(archive);
            RequestBody body = RequestBody.fromFile(archive);
            attempt("store the image's files", () -> files.putObject(put -> put.bucket(settings.bucket()).key(object), body));
        } catch (IOException e) {
            throw new RunnerException("Could not prepare the image", e);
        } finally {
            delete(archive);
        }
        attempt("build the image", () -> aws.createMicrovmImage(image -> image
                // Without this, AWS keeps capabilities that Docker inside the machine needs.
                .additionalOsCapabilitiesWithStrings(root ? List.of("ALL") : List.of())
                .name(name)
                .codeArtifact(artifact -> artifact.uri("s3://" + settings.bucket() + "/" + object))
                .baseImageArn(managed("microvm-image:al2023-1"))
                .buildRoleArn(settings.buildRole())
                .egressNetworkConnectors(connector)
                .cpuConfigurations(cpu -> cpu.architecture(settings.architecture()))
                .resources(resources -> resources.minimumMemoryInMiB(size))
                .hooks(hooks -> hooks.port(AGENT_PORT)
                        .microvmImageHooks(hook -> hook.ready(HookState.ENABLED).readyTimeoutInSeconds(60)))));
    }

    private Optional<GetMicrovmImageResponse> findImage(String name) {
        try {
            return Optional.of(attempt("find the image", () -> aws.getMicrovmImage(get -> get.imageIdentifier(name))))
                    .filter(image -> image.state() != MicrovmImageState.DELETED);
        } catch (NotFound e) {
            return Optional.empty();
        }
    }

    private void deleteImage(String name) {
        attempt("remove an image that failed", () -> aws.deleteMicrovmImage(delete -> delete.imageIdentifier(name)));
        Instant deadline = Instant.now().plus(START_TIMEOUT);
        for (var image = findImage(name); image.isPresent(); image = findImage(name)) {
            if (image.get().state() == MicrovmImageState.DELETE_FAILED || Instant.now().isAfter(deadline)) {
                throw new RunnerException("AWS can't remove the image " + name + ", which failed before");
            }
            sleep(settings.pollInterval());
        }
    }

    private static boolean isReady(GetMicrovmImageResponse image) {
        return switch (image.state()) {
            case CREATED, UPDATED -> true;
            default -> false;
        };
    }

    private static boolean isInProgress(GetMicrovmImageResponse image) {
        return switch (image.state()) {
            case CREATING, UPDATING, DELETING -> true;
            default -> false;
        };
    }

    /** Best effort: the build itself does not depend on its log. */
    private void copyBuildLog(String name, Instant start, OutputListener output) {
        try {
            logs.filterLogEventsPaginator(filter -> filter.logGroupName("/aws/lambda-microvms/" + name).startTime(start.toEpochMilli()))
                    .events()
                    .forEach(event -> output.onOutput(OutputListener.Stream.STDOUT,
                            (event.message().stripTrailing() + "\n").getBytes(StandardCharsets.UTF_8)));
        } catch (SdkException e) {
            log.warn("The build log of {} can't be read: {}", name, e.getMessage());
        }
    }

    @Override
    public String create(ContainerSpec spec) {
        String connector = spec.usesGateway() ? gatewayConnector() : settings.closedConnector();
        String image = spec.image().startsWith("arn:") ? spec.image()
                : image(spec.image(), sizeFor(spec.cpu(), spec.memoryBytes()), connector, IMAGE_TIMEOUT, (stream, data) -> { }, spec.root(),
                        target -> ImageSource.write(spec.image(), agent(), target));
        int seconds = (int) Math.clamp(spec.maxLifetime().toSeconds(), 1, MAX_SECONDS);
        // First, so that the run is on the list whatever happens next.
        remember(spec.runId(), "");
        // Makes a repeated request start only one. Another one each time, or a run that continues in a new
        // container would get its old one back.
        String token = spec.runId() + "-" + UUID.randomUUID().toString().substring(0, 8);
        RunMicrovmResponse machine = attempt("start the container", () -> aws.runMicrovm(run -> run
                .imageIdentifier(image)
                .clientToken(token)
                .maximumDurationInSeconds(seconds)
                // Only Epi pauses. AWS would take a long and silent step for idleness.
                .idlePolicy(idle -> idle.maxIdleDurationSeconds(MAX_SECONDS).suspendedDurationSeconds(MAX_SECONDS)
                        .autoResumeEnabled(false))
                .ingressNetworkConnectors(managed("network-connector:aws-network-connector:HTTP_INGRESS"))
                .egressNetworkConnectors(connector)
                // What a project prints stays in Epi's own log.
                .logging(logging -> logging.disabled(disabled -> { }))));
        String id = machine.microvmId();
        remember(spec.runId(), id);
        waitFor(id, MicrovmState.RUNNING);
        setUp(id, spec, seconds);
        return id;
    }

    private void setUp(String id, ContainerSpec spec, int seconds) {
        var body = Map.of("env", spec.environment(), "files", spec.files(), "max_lifetime_seconds", seconds);
        Instant deadline = Instant.now().plus(START_TIMEOUT);
        boolean answerLost = false;
        while (true) {
            try {
                call(id, json("PUT", "/v1/setup", body), OutputStream.nullOutputStream(), Duration.ofSeconds(20));
                return;
            } catch (Refused e) {
                if (answerLost && e.status == 409) {
                    return; // an earlier request got there
                }
                throw e;
            } catch (Unreachable e) {
                answerLost = true;
                if (Instant.now().isAfter(deadline) || isGone(id)) {
                    throw new RunnerException("The container did not become ready", e);
                }
                sleep(settings.pollInterval());
            }
        }
    }

    /**
     * A pause breaks all connections, so the command runs on its own, and its output comes in pages.
     * A page that got lost is asked for again.
     */
    @Override
    public ExecResult exec(String id, Command command, OutputListener output) {
        String job = "/v1/jobs/" + UUID.randomUUID();
        Instant deadline = Instant.now().plus(command.timeout()).plus(PAGE_TIMEOUT);
        repeat(id, deadline, () ->
                call(id, json("PUT", job, execRequest(command)), OutputStream.nullOutputStream(), PAGE_TIMEOUT));
        var answer = newExecAnswer(output);
        while (!answer.isComplete()) {
            repeat(id, deadline, () -> {
                answer.forgetUnfinishedLine();
                var request = new AgentRequest("GET", job + "?from=" + answer.count(), InputStream.nullInputStream(), 0);
                call(id, request, answer, PAGE_TIMEOUT);
            });
        }
        return answer.result();
    }

    /** Repeats a request after a lost connection, but not once the container is gone. Waits while it is paused. */
    private void repeat(String id, Instant deadline, Runnable request) {
        int failures = 0;
        while (true) {
            try {
                request.run();
                return;
            } catch (Unreachable e) {
                MicrovmState state = stateOf(id);
                switch (state) {
                    case SUSPENDING, SUSPENDED -> { } // the run's own limit decides how long
                    case RUNNING -> {
                        failures++;
                        if (failures > MAX_FAILURES || Instant.now().isAfter(deadline)) {
                            throw e;
                        }
                    }
                    default -> throw new RunnerException("The container stopped before the command finished", e);
                }
                sleep(settings.pollInterval());
            }
        }
    }

    /** The connection broke, which says nothing about the container. */
    private static final class Unreachable extends RunnerException {
        Unreachable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The agent answered, and said no. */
    private static final class Refused extends RunnerException {
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    @Override
    protected void call(String id, AgentRequest request, OutputStream answer, Duration timeout) {
        Access connection = access(id);
        String endpoint = connection.endpoint().contains("://") ? connection.endpoint() : "https://" + connection.endpoint();
        InputStream sent = request.body();
        HttpRequest message = HttpRequest.newBuilder(URI.create(endpoint + request.path()))
                .header(AUTH_HEADER, connection.token())
                .header(PORT_HEADER, Integer.toString(AGENT_PORT))
                .timeout(timeout)
                .method(request.method(), request.bodyLength() == 0 ? BodyPublishers.noBody()
                        : BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> sent), request.bodyLength()))
                .build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(message, BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            throw interrupted(e);
        } catch (IOException e) {
            throw new Unreachable("Could not reach the container: " + e.getMessage(), e);
        }
        try (InputStream body = response.body(); var watch = new Watch(body, timeout)) {
            if (response.statusCode() >= 300) {
                String error = new String(body.readNBytes(MAX_ERROR), StandardCharsets.UTF_8).strip();
                throw refused(id, response.statusCode(), error);
            }
            copy(body, answer);
        } catch (IOException e) {
            throw new Unreachable("Lost the connection to the container", e);
        }
    }

    private RunnerException refused(String id, int status, String error) {
        return switch (status) {
            case 403 -> { // AWS itself: the token is no longer valid
                connections.remove(id);
                yield new Unreachable("AWS refused the connection to the container", null);
            }
            case 429, 500, 502, 503, 504 -> new Unreachable("The container did not answer (" + status + ")", null);
            default -> new Refused(status, "The container could not do this: " + error);
        };
    }

    /** Only a failure to read is a lost connection. One of {@code to} is the caller's own. */
    private static void copy(InputStream from, OutputStream to) throws IOException {
        byte[] buffer = new byte[1 << 16];
        for (int n = from.read(buffer); n >= 0; n = from.read(buffer)) {
            try {
                to.write(buffer, 0, n);
            } catch (IOException e) {
                throw new RunnerException("The container's answer could not be used: " + e.getMessage(), e);
            }
        }
    }

    /** Ends an answer that takes too long. Java's own timeout only covers the time until an answer starts. */
    private static final class Watch implements AutoCloseable {

        private final AtomicBoolean done = new AtomicBoolean();
        private final Thread thread;

        Watch(InputStream body, Duration timeout) {
            thread = Thread.startVirtualThread(() -> {
                try {
                    Thread.sleep(timeout);
                    if (!done.get()) {
                        body.close();
                    }
                } catch (InterruptedException | IOException e) {
                    // there is nothing left to end
                }
            });
        }

        @Override
        public void close() {
            done.set(true);
            thread.interrupt();
        }
    }

    private Access access(String id) {
        return connections.compute(id, (key, current) -> {
            if (current != null && Instant.now().isBefore(current.renewAt())) {
                return current;
            }
            String endpoint = current == null ? machine(id).endpoint() : current.endpoint();
            String token = attempt("get access to the container", () -> aws.createMicrovmAuthToken(create -> create
                    .microvmIdentifier(id)
                    .expirationInMinutes(TOKEN_MINUTES)
                    .allowedPorts(PortSpecification.fromPort(AGENT_PORT)))).authToken().get(AUTH_HEADER);
            return new Access(endpoint, token, Instant.now().plus(TOKEN_USE));
        });
    }

    private GetMicrovmResponse machine(String id) {
        return attempt("find the container", () -> aws.getMicrovm(get -> get.microvmIdentifier(id)));
    }

    private MicrovmState stateOf(String id) {
        try {
            return machine(id).state();
        } catch (NotFound e) {
            return MicrovmState.TERMINATED;
        }
    }

    private boolean isGone(String id) {
        return isGone(stateOf(id));
    }

    private static boolean isGone(MicrovmState state) {
        return state == MicrovmState.TERMINATING || state == MicrovmState.TERMINATED;
    }

    private void waitFor(String id, MicrovmState wanted) {
        Instant deadline = Instant.now().plus(START_TIMEOUT);
        for (MicrovmState state = stateOf(id); state != wanted; state = stateOf(id)) {
            if (isGone(state) || Instant.now().isAfter(deadline)) {
                throw new RunnerException("The container is " + state + " and not " + wanted);
            }
            sleep(settings.pollInterval());
        }
    }

    @Override
    public void pause(String id) {
        attempt("pause the container", () -> aws.suspendMicrovm(suspend -> suspend.microvmIdentifier(id)));
        waitFor(id, MicrovmState.SUSPENDED);
    }

    @Override
    public void resume(String id) {
        attempt("resume the container", () -> aws.resumeMicrovm(resume -> resume.microvmIdentifier(id)));
        waitFor(id, MicrovmState.RUNNING);
    }

    @Override
    public void destroy(UUID run) {
        String id;
        try {
            id = attempt("find the run", () -> files.getObjectAsBytes(get -> get.bucket(settings.bucket()).key(objectOf(run))))
                    .asUtf8String();
        } catch (NotFound e) {
            return;
        }
        if (!id.isEmpty()) { // else it never started, or list() finds it as unknown
            terminate(id);
            while (!isGone(id)) {
                sleep(settings.pollInterval());
            }
        }
        forget(run);
    }

    private void terminate(String id) {
        connections.remove(id);
        try {
            attempt("destroy the container", () -> aws.terminateMicrovm(terminate -> terminate.microvmIdentifier(id)));
        } catch (NotFound alreadyGone) {
            // the goal is reached
        }
    }

    @Override
    public Set<UUID> list() {
        // In this order, so that a MicroVM that is just starting can't look like an unknown one for long.
        List<MicrovmItem> machines = attempt("list the containers", () -> aws.listMicrovmsPaginator(list -> { })
                .items().stream()
                .filter(machine -> machine.imageArn().contains(":microvm-image:" + prefix) && !isGone(machine.state()))
                .toList());
        Set<String> alive = new HashSet<>(machines.stream().map(MicrovmItem::microvmId).toList());
        Set<String> known = new HashSet<>();
        Set<UUID> runs = new HashSet<>();
        for (S3Object object : attempt("list the runs", () -> files.listObjectsV2Paginator(
                list -> list.bucket(settings.bucket()).prefix(objectOf(null))).contents().stream().toList())) {
            UUID run = UUID.fromString(object.key().substring(object.key().lastIndexOf('/') + 1));
            String id;
            try {
                id = attempt("read a run", () -> files.getObjectAsBytes(get -> get.bucket(settings.bucket()).key(object.key())))
                        .asUtf8String();
            } catch (NotFound justDestroyed) {
                continue;
            }
            known.add(id);
            // One that started after the list was made is not on it, so look again before saying that it has ended.
            if (id.isEmpty() || alive.contains(id) || !isGone(id)) {
                runs.add(run);
            } else {
                forget(run);
            }
        }
        for (MicrovmItem machine : machines) {
            if (!known.contains(machine.microvmId()) && machine.startedAt().isBefore(Instant.now().minus(UNKNOWN_FOR))) {
                log.warn("Destroying the container {}, which belongs to no run", machine.microvmId());
                terminate(machine.microvmId());
            }
        }
        return runs;
    }

    /** @param run null for what all of them start with */
    private String objectOf(UUID run) {
        return "runs/" + prefix + "/" + (run == null ? "" : run);
    }

    private void remember(UUID run, String id) {
        attempt("record the container", () -> files.putObject(
                put -> put.bucket(settings.bucket()).key(objectOf(run)), RequestBody.fromString(id)));
    }

    private void forget(UUID run) {
        attempt("forget the container", () -> files.deleteObject(delete -> delete.bucket(settings.bucket()).key(objectOf(run))));
    }

    private String gatewayConnector() {
        if (settings.gatewayConnector() == null || settings.gatewayConnector().isBlank()) {
            throw new RunnerException("There is no gateway on AWS yet, so projects there can't request anything");
        }
        return settings.gatewayConnector();
    }

    static int sizeFor(double cpu, long memoryBytes) {
        return SIZES.stream()
                .filter(size -> size * 4L << 20 >= memoryBytes && size * 4 / 2048.0 >= cpu)
                .findFirst()
                .orElseThrow(() -> new RunnerException("AWS has no container with more than 16 CPUs or 32 GB of memory"));
    }

    private String managed(String resource) {
        return "arn:aws:lambda:" + settings.region() + ":aws:" + resource;
    }

    private byte[] agent() {
        String name = settings.architecture() == Architecture.X86_64 ? "amd64" : "arm64";
        try (InputStream agent = AwsRunner.class.getResourceAsStream("/epi-agent/" + name)) {
            return agent.readAllBytes();
        } catch (IOException e) {
            throw new RunnerException("Could not read the agent", e);
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void delete(Path file) {
        try {
            if (file != null) {
                Files.delete(file);
            }
        } catch (IOException e) {
            log.warn("Could not delete {}", file, e);
        }
    }

    private static void sleep(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    private static RunnerException interrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        return new RunnerException("Interrupted", e);
    }

    private static final class NotFound extends RunnerException {
        NotFound(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static <T> T attempt(String action, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (ResourceNotFoundException | software.amazon.awssdk.services.s3.model.NoSuchKeyException e) {
            throw new NotFound("Could not " + action + ": it does not exist", e);
        } catch (SdkException e) {
            throw new RunnerException("Could not " + action + " on AWS (" + e.getMessage() + ")", e);
        }
    }
}
