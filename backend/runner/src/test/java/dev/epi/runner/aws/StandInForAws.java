package dev.epi.runner.aws;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsRequest;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilterLogEventsResponse;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmImageRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmImageResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.DeleteMicrovmImageRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.DeleteMicrovmImageResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmImageRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmImageResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.ListMicrovmsRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.ListMicrovmsResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmImageState;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmItem;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambdamicrovms.model.ResumeMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.ResumeMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.SuspendMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.SuspendMicrovmResponse;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Behaves like the parts of AWS that {@link AwsRunner} uses, as Amazon documents them, with a Docker
 * container for each MicroVM. It shows that the runner does its part. It can't show that AWS does,
 * above all not that a MicroVM's network is closed.
 */
final class StandInForAws implements AutoCloseable {

    /** Carries out the next request to any container, but breaks the connection instead of answering. */
    final AtomicBoolean loseNextAnswer = new AtomicBoolean();
    private final String network = "epi-aws-" + UUID.randomUUID();
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, String> images = new ConcurrentHashMap<>();
    private final Map<String, String> buildLogs = new ConcurrentHashMap<>();
    private final Map<String, Machine> machines = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();

    StandInForAws() {
        docker(null, "network", "create", "--internal", network);
    }

    private final class Machine {

        final String id = "microvm-" + UUID.randomUUID();
        final Instant startedAt = Instant.now();
        final RunMicrovmRequest request;
        final Set<String> tokens = ConcurrentHashMap.newKeySet();
        final Set<HttpExchange> open = ConcurrentHashMap.newKeySet();
        final HttpServer endpoint;
        final String address;
        volatile boolean suspended;

        Machine(RunMicrovmRequest request) throws IOException {
            this.request = request;
            String image = request.imageIdentifier().substring(request.imageIdentifier().lastIndexOf(':') + 1);
            docker(null, "run", "-d", "--rm", "--network", network, "--name", id, "epi-aws-test:" + image);
            address = docker(null, "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", id).strip();
            endpoint = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            endpoint.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            endpoint.createContext("/", this::forward);
            endpoint.start();
        }

        MicrovmState state() {
            boolean exists = docker(null, "ps", "-aq", "--filter", "name=" + id).isBlank();
            return exists ? MicrovmState.TERMINATED : suspended ? MicrovmState.SUSPENDED : MicrovmState.RUNNING;
        }

        private void forward(HttpExchange exchange) throws IOException {
            open.add(exchange);
            try (exchange) {
                if (!tokens.contains(String.valueOf(exchange.getRequestHeaders().getFirst("X-aws-proxy-auth")))
                        || !"7070".equals(exchange.getRequestHeaders().getFirst("X-aws-proxy-port"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                if (suspended) {
                    exchange.sendResponseHeaders(502, -1);
                    return;
                }
                byte[] body = exchange.getRequestBody().readAllBytes();
                var request = HttpRequest.newBuilder(URI.create("http://" + address + ":7070" + exchange.getRequestURI()))
                        .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body)).build();
                HttpResponse<InputStream> response;
                try {
                    response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
                } catch (IOException e) {
                    exchange.sendResponseHeaders(502, -1);
                    return;
                }
                if (loseNextAnswer.getAndSet(false)) {
                    return; // closes the connection
                }
                exchange.sendResponseHeaders(response.statusCode(), response.statusCode() == 204 ? -1 : 0);
                if (response.statusCode() != 204) {
                    response.body().transferTo(exchange.getResponseBody());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                open.remove(exchange);
            }
        }

        void breakConnections() {
            open.forEach(HttpExchange::close);
        }
    }

    final LambdaMicrovmsClient lambda = new LambdaMicrovmsClient() {

        @Override
        public CreateMicrovmImageResponse createMicrovmImage(CreateMicrovmImageRequest request) {
            String name = request.name();
            images.put(name, "CREATING");
            Thread.startVirtualThread(() -> {
                try {
                    byte[] context = tar(objects.get(request.codeArtifact().uri().replaceFirst("s3://[^/]+/", "")));
                    buildLogs.put(name, docker(context, "build", "--network", "none", "-t", "epi-aws-test:" + name, "-"));
                    images.put(name, "CREATED");
                } catch (RuntimeException e) {
                    buildLogs.put(name, String.valueOf(e.getMessage()));
                    images.put(name, "CREATE_FAILED");
                }
            });
            return CreateMicrovmImageResponse.builder().name(name).state(MicrovmImageState.CREATING).build();
        }

        @Override
        public GetMicrovmImageResponse getMicrovmImage(GetMicrovmImageRequest request) {
            String state = images.get(request.imageIdentifier());
            if (state == null) {
                throw missing();
            }
            return GetMicrovmImageResponse.builder().state(state)
                    .imageArn("arn:aws:lambda:test:123456789012:microvm-image:" + request.imageIdentifier()).build();
        }

        @Override
        public DeleteMicrovmImageResponse deleteMicrovmImage(DeleteMicrovmImageRequest request) {
            images.remove(request.imageIdentifier());
            return DeleteMicrovmImageResponse.builder().build();
        }

        @Override
        public RunMicrovmResponse runMicrovm(RunMicrovmRequest request) {
            for (Machine machine : machines.values()) {
                if (machine.request.clientToken().equals(request.clientToken())) {
                    return RunMicrovmResponse.builder().microvmId(machine.id).build();
                }
            }
            try {
                var machine = new Machine(request);
                machines.put(machine.id, machine);
                return RunMicrovmResponse.builder().microvmId(machine.id).state(MicrovmState.PENDING).build();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public GetMicrovmResponse getMicrovm(GetMicrovmRequest request) {
            Machine machine = machine(request.microvmIdentifier());
            return GetMicrovmResponse.builder().microvmId(machine.id).state(machine.state())
                    .endpoint("http://127.0.0.1:" + machine.endpoint.getAddress().getPort()).build();
        }

        @Override
        public ListMicrovmsResponse listMicrovms(ListMicrovmsRequest request) {
            return ListMicrovmsResponse.builder().items(machines.values().stream().map(machine -> MicrovmItem.builder()
                    .microvmId(machine.id).imageArn(machine.request.imageIdentifier()).startedAt(machine.startedAt)
                    .state(machine.state()).build()).toList()).build();
        }

        @Override
        public CreateMicrovmAuthTokenResponse createMicrovmAuthToken(CreateMicrovmAuthTokenRequest request) {
            String token = UUID.randomUUID().toString();
            machine(request.microvmIdentifier()).tokens.add(token);
            return CreateMicrovmAuthTokenResponse.builder().authToken(Map.of("X-aws-proxy-auth", token)).build();
        }

        @Override
        public SuspendMicrovmResponse suspendMicrovm(SuspendMicrovmRequest request) {
            Machine machine = machine(request.microvmIdentifier());
            machine.suspended = true;
            docker(null, "pause", machine.id);
            machine.breakConnections();
            return SuspendMicrovmResponse.builder().build();
        }

        @Override
        public ResumeMicrovmResponse resumeMicrovm(ResumeMicrovmRequest request) {
            Machine machine = machine(request.microvmIdentifier());
            docker(null, "unpause", machine.id);
            machine.suspended = false;
            return ResumeMicrovmResponse.builder().build();
        }

        @Override
        public TerminateMicrovmResponse terminateMicrovm(TerminateMicrovmRequest request) {
            Machine machine = machine(request.microvmIdentifier());
            if (machine.state() != MicrovmState.TERMINATED) {
                docker(null, "rm", "-f", machine.id);
            }
            machine.breakConnections();
            return TerminateMicrovmResponse.builder().build();
        }

        private Machine machine(String id) {
            Machine machine = machines.get(id);
            if (machine == null) {
                throw missing();
            }
            return machine;
        }

        private AwsServiceException missing() {
            return ResourceNotFoundException.builder().message("not found").build();
        }

        @Override
        public String serviceName() {
            return "lambda";
        }

        @Override
        public void close() {}
    };

    final S3Client s3 = new S3Client() {

        @Override
        public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
            try (InputStream content = body.contentStreamProvider().newStream()) {
                objects.put(request.key(), content.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return PutObjectResponse.builder().build();
        }

        @Override
        public <T> T getObject(GetObjectRequest request, ResponseTransformer<GetObjectResponse, T> transformer) {
            byte[] content = objects.get(request.key());
            if (content == null) {
                throw NoSuchKeyException.builder().message("not found").build();
            }
            var answer = GetObjectResponse.builder().contentLength((long) content.length).build();
            try {
                return transformer.transform(answer,
                        AbortableInputStream.create(new java.io.ByteArrayInputStream(content)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public ListObjectsV2Response listObjectsV2(ListObjectsV2Request request) {
            return ListObjectsV2Response.builder().isTruncated(false).contents(objects.keySet().stream()
                    .filter(key -> key.startsWith(request.prefix())).map(key -> S3Object.builder().key(key).build()).toList()).build();
        }

        @Override
        public DeleteObjectResponse deleteObject(DeleteObjectRequest request) {
            objects.remove(request.key());
            return DeleteObjectResponse.builder().build();
        }

        @Override
        public String serviceName() {
            return "s3";
        }

        @Override
        public void close() {}
    };

    final CloudWatchLogsClient logs = new CloudWatchLogsClient() {

        @Override
        public FilterLogEventsResponse filterLogEvents(FilterLogEventsRequest request) {
            String log = buildLogs.get(request.logGroupName().replace("/aws/lambda-microvms/", ""));
            return FilterLogEventsResponse.builder()
                    .events(log.lines().map(line -> software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent.builder()
                            .message(line).build()).toList()).build();
        }

        @Override
        public String serviceName() {
            return "logs";
        }

        @Override
        public void close() {}
    };

    @Override
    public void close() {
        machines.values().forEach(machine -> {
            if (machine.state() != MicrovmState.TERMINATED) {
                docker(null, "rm", "-f", machine.id);
            }
            machine.endpoint.stop(0);
        });
        images.keySet().forEach(name -> {
            if (images.get(name).equals("CREATED")) {
                docker(null, "rmi", "epi-aws-test:" + name);
            }
        });
        docker(null, "network", "rm", network);
    }

    private static byte[] tar(byte[] zip) {
        var bytes = new ByteArrayOutputStream();
        try (var from = ZipFile.builder().setByteArray(zip).get(); var to = new TarArchiveOutputStream(bytes)) {
            for (var entries = from.getEntries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                byte[] content = from.getInputStream(entry).readAllBytes();
                var copy = entry.isUnixSymlink() ? new TarArchiveEntry(entry.getName(), TarArchiveEntry.LF_SYMLINK)
                        : new TarArchiveEntry(entry.getName());
                if (entry.isUnixSymlink()) {
                    copy.setLinkName(new String(content, StandardCharsets.UTF_8));
                    content = new byte[0];
                }
                copy.setMode(entry.getUnixMode() & 0777);
                copy.setSize(content.length);
                to.putArchiveEntry(copy);
                to.write(content);
                to.closeArchiveEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static String docker(byte[] input, String... arguments) {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Path file = null;
        try {
            var builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().put("DOCKER_BUILDKIT", "0");
            if (input != null) {
                file = Files.createTempFile("epi-aws-", ".tar");
                Files.write(file, input);
                builder.redirectInput(file.toFile());
            }
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0) {
                throw new IllegalStateException(output);
            }
            return output;
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            if (file != null) {
                file.toFile().delete();
            }
        }
    }
}
