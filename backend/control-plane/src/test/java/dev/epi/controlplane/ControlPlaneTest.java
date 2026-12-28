package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.epi.runner.ContainerSpec;
import dev.epi.runner.docker.DockerRunner;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The whole backend with a real Postgres and real containers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"epi.cleanup-interval=1h", "epi.limits.max-log-size=2KB"})
@Testcontainers
class ControlPlaneTest {

    private static final String IMAGE = "alpine:3.22";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @TempDir
    static Path home;

    @DynamicPropertySource
    static void tokenFile(DynamicPropertyRegistry registry) {
        registry.add("epi.token-file", () -> home.resolve("token"));
    }

    @Autowired RunService runs;
    @Autowired RunStore store;
    @Autowired Cleanup cleanup;
    @Autowired DockerRunner docker;
    @LocalServerPort int port;

    @Test
    void carriesOutARunAndDestroysItsContainer() throws Exception {
        Run run = waitUntilOver(start("""
                version: 1
                workflows:
                  build:
                    inputs: [who]
                    steps:
                      - run: mkdir out && echo "hello $EPI_INPUT_WHO" | tee out/greeting
                      - run: cat src/note.txt
                    keep: { files: [out/] }
                """, "build", Map.of("who", "$(id); world")));

        assertThat(run.outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(run.reason()).isNull();
        assertThat(store.events(run.id())).extracting(RunStore.Event::toState).containsExactly(
                RunState.REQUESTED, RunState.PROVISIONING, RunState.PREPARING, RunState.RUNNING,
                RunState.COLLECTING, RunState.DESTROYED);
        assertThat(logOf(run)).contains("hello $(id); world\n", "a note\n", "Step 2 of 2");
        assertThat(resultsOf(run)).isEqualTo("out/greeting=hello $(id); world\n");
        assertThat(docker.list()).isEmpty();
    }

    @Test
    void stopsAtAFailedStepButKeepsTheFiles() throws Exception {
        Run run = waitUntilOver(start(workflow("echo partial > report; exit 4", "echo never"), "test", Map.of()));
        assertThat(run.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.reason()).isEqualTo("Step 1 ended with exit code 4");
        assertThat(logOf(run)).doesNotContain("never");
        assertThat(resultsOf(run)).isEqualTo("report=partial\n");
    }

    @Test
    void endsARunAtItsMaximumDuration() throws Exception {
        String config = "{version: 1, resources: {max_duration: 4s}, workflows: {test: {steps: [{run: sleep 60}]}}}";
        Run run = waitUntilOver(start(config, "test", Map.of()));
        assertThat(run.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.reason()).contains("took longer than");
        assertThat(docker.list()).isEmpty();
    }

    @Test
    void cancelsARunningRun() throws Exception {
        Run run = start(workflow("echo started; sleep 60"), "test", Map.of());
        waitFor(() -> logOf(run).contains("started\n"));
        runs.cancel(run.id());
        Run over = waitUntilOver(run);
        assertThat(over.outcome()).isEqualTo(Outcome.CANCELLED);
        assertThat(docker.list()).isEmpty();
    }

    @Test
    void failsClearlyWhenTheImageDoesNotExist() throws Exception {
        Run run = waitUntilOver(runs.start("p", "s", "test", "local", Map.of(),
                archive(workflow("true"), "{\"image\": \"epi.invalid/none:1\"}")));
        assertThat(run.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.reason()).contains("epi.invalid/none:1");
    }

    @Test
    void limitsTheStoredLog() throws Exception {
        Run run = waitUntilOver(start(workflow("head -c 100000 /dev/zero | tr '\\0' x"), "test", Map.of()));
        assertThat(run.outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(logOf(run).length()).isBetween(2048, 2500);
        assertThat(logOf(run)).contains("log is full");
    }

    @Test
    void cleansUpWhatADeadBackendLeftBehind() {
        // A run that no thread of this process knows, as after a crash, and a container without any run.
        Run abandoned = store.create(UUID.randomUUID(), "p", "s", "test", "local");
        store.transition(abandoned.id(), RunState.PROVISIONING, null);
        docker.create(new ContainerSpec(abandoned.id(), IMAGE, 1, 64L << 20, Duration.ofMinutes(5), null));
        docker.create(new ContainerSpec(UUID.randomUUID(), IMAGE, 1, 64L << 20, Duration.ofMinutes(5), null));

        cleanup.cleanUp();

        assertThat(docker.list()).isEmpty();
        Run closed = store.find(abandoned.id()).orElseThrow();
        assertThat(closed.state()).isEqualTo(RunState.DESTROYED);
        assertThat(closed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(closed.reason()).contains("backend stopped");
    }

    @Test
    void cleanupLeavesActiveRunsAlone() throws Exception {
        Run run = start(workflow("echo started; sleep 2"), "test", Map.of());
        waitFor(() -> logOf(run).contains("started\n"));
        cleanup.cleanUp();
        assertThat(waitUntilOver(run).outcome()).isEqualTo(Outcome.SUCCEEDED);
    }

    @Test
    void refusesInvalidStateChanges() {
        Run run = store.create(UUID.randomUUID(), "p", "s", "test", "local");
        assertThatThrownBy(() -> store.transition(run.id(), RunState.RUNNING, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.find(run.id()).orElseThrow().state()).isEqualTo(RunState.REQUESTED);
        assertThat(store.events(run.id())).hasSize(1);
        cleanup.cleanUp();
    }

    @Test
    void refusesWhatItCantDo() {
        assertThatThrownBy(() -> start(workflow("true"), "other", Map.of())).hasMessageContaining("has: test");
        assertThatThrownBy(() -> start(workflow("true"), "test", Map.of("x", "1"))).hasMessageContaining("Unknown inputs");
        assertThatThrownBy(() -> runs.start("p", "s", "test", "aws", Map.of(), archive(workflow("true"), "{}")))
                .hasMessageContaining("Available: local");
        assertThatThrownBy(() -> start(
                "{version: 1, hooks: {after_start: a}, workflows: {test: {steps: [{run: a}]}}}", "test", Map.of()))
                .hasMessageContaining("Not supported yet");
        assertThatThrownBy(() -> start(
                "{version: 1, resources: {memory: 900gb}, workflows: {test: {steps: [{run: a}]}}}", "test", Map.of()))
                .hasMessageContaining("limit");
    }

    @Test
    void onlyAnswersCallersWithTheToken() throws Exception {
        String token = Files.readString(home.resolve("token"));
        assertThat(status("/v1/runs", null)).isEqualTo(401);
        assertThat(status("/v1/runs", "wrong")).isEqualTo(401);
        assertThat(status("/v1/runs", token)).isEqualTo(200);
        assertThat(status("/v1/runs/" + UUID.randomUUID(), token)).isEqualTo(404);
        assertThat(Files.getPosixFilePermissions(home.resolve("token"))).hasSize(2);
    }

    private int status(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private static String workflow(String... steps) {
        return "version: 1\nworkflows:\n  test:\n    keep: { files: [report] }\n    steps:\n"
                + List.of(steps).stream().map(step -> "      - run: |\n          " + step + "\n").collect(Collectors.joining());
    }

    private Run start(String epiYaml, String workflow, Map<String, String> inputs) throws IOException {
        return runs.start("p", "s", workflow, "local", inputs, archive(epiYaml, "{\"image\": \"" + IMAGE + "\"}"));
    }

    private static Path archive(String epiYaml, String devContainer) throws IOException {
        Path file = Files.createTempFile("epi-test-", ".tar.gz");
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(Files.newOutputStream(file)))) {
            var files = Map.of(".epi/epi.yaml", epiYaml, ".devcontainer/devcontainer.json", devContainer, "src/note.txt", "a note\n");
            for (var item : files.entrySet()) {
                byte[] content = item.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(item.getKey());
                entry.setSize(content.length);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        }
        return file;
    }

    private String logOf(Run run) {
        var all = new ByteArrayOutputStream();
        store.logs(run.id(), 0, 10_000).forEach(entry -> all.writeBytes(entry.data()));
        return all.toString(StandardCharsets.UTF_8);
    }

    private String resultsOf(Run run) throws IOException {
        var found = new StringBuilder();
        var archive = new ByteArrayInputStream(store.results(run.id()).orElseThrow());
        try (var tar = new TarArchiveInputStream(new GzipCompressorInputStream(archive))) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                found.append(entry.getName()).append('=').append(new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return found.toString();
    }

    private Run waitUntilOver(Run run) throws InterruptedException {
        waitFor(() -> !runs.isActive(run.id()));
        Run over = store.find(run.id()).orElseThrow();
        assertThat(over.state()).isEqualTo(RunState.DESTROYED);
        return over;
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
