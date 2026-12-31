package dev.epi.controlplane;

import org.springframework.jdbc.core.simple.JdbcClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.epi.runner.Consumption;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.docker.DockerRunner;
import dev.epi.schema.EpiConfig;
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
import java.util.HashMap;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The whole backend with a real Postgres and real containers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"epi.cleanup-interval=1h", "epi.limits.max-log-size=6KB", "epi.limits.keep-paused=4s",
            "epi.limits.monthly-spend=5000",
            "epi.prices.local.cpu-hour=3600", "epi.prices.local.gb-hour=0", "epi.gateway.enabled=true", "epi.alert-interval=1h", "epi.triggers.interval=1h", "epi.health.interval=1h", "epi.health.first-look=1h", "epi.prebuilds.interval=1h", "epi.skill-sources.first-look=1h",
            "epi.gateway.host-address=127.0.0.1",
            "epi.gateway.internal-port=17700"})
@Testcontainers
class ControlPlaneTest {

    private static final String IMAGE = "alpine:3.22";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    /** These play the gateway. For the backend they only need to exist. */
    @Container
    static final GenericContainer<?> proxyContainer = new GenericContainer<>(IMAGE).withCommand("sleep", "600");
    @Container
    static final GenericContainer<?> aiContainer = new GenericContainer<>(IMAGE).withCommand("sleep", "600");

    @TempDir
    static Path home;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(home.resolve("secrets"), "# comment\nANTHROPIC_API_KEY=real-ai-key\nTOKEN = real-token\n");
        Files.writeString(home.resolve("ca.pem"), aCertificate());
        registry.add("epi.token-file", () -> home.resolve("token"));
        registry.add("epi.saved-directory", () -> home.resolve("saved"));
        registry.add("epi.secrets-file", () -> home.resolve("secrets"));
        registry.add("epi.vault-key-file", () -> home.resolve("vault-key").toString());
        registry.add("epi.gateway.certificate-file", () -> home.resolve("ca.pem"));
        registry.add("epi.gateway.proxy-container", proxyContainer::getContainerId);
        registry.add("epi.gateway.ai-container", aiContainer::getContainerId);
    }

    private static String aCertificate() {
        try {
            var factory = javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
            factory.init((java.security.KeyStore) null);
            var certificate = ((javax.net.ssl.X509TrustManager) factory.getTrustManagers()[0]).getAcceptedIssuers()[0];
            return "-----BEGIN CERTIFICATE-----\n" + java.util.Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final EpiConfig.Resources RESOURCES = new EpiConfig.Resources(1, 64L << 20, Duration.ofMinutes(5));

    @Autowired RunService runs;
    @Autowired Costs costs;
    @Autowired Sessions sessions;
    @Autowired RunStore store;
    @Autowired Approvals approvals;
    @Autowired Audit audit;
    @Autowired Gateway gateway;
    @Autowired Cleanup cleanup;
    @Autowired Vault vault;
    @Autowired Telemetry telemetry;
    @Autowired InternalController internal;
    @Autowired Secrets secrets;
    @Autowired Workspaces workspaces;
    @Autowired ConfigurationController configurations;
    @Autowired Budgets budgets;
    @Autowired Alerts alerts;
    @Autowired OutageStore outages;
    @Autowired HealthParts healthParts;
    @Autowired HealthController healthController;
    @Autowired Models models;
    @Autowired Skills skills;
    @Autowired SkillSourceStore skillSources;
    @Autowired Tools tools;
    @Autowired ConfigurationCheck check;
    @Autowired TriggerStore triggerStore;
    @Autowired Traffic traffic;
    @Autowired MachineUsage machineUsage;
    @Autowired MachineUsageController usages;
    @Autowired TrafficController traffics;
    @Autowired PrebuildStore prebuildStore;
    @Autowired WorkspaceStore workspaceStore;
    @Autowired EpiProperties properties;
    @Autowired JdbcClient db;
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
        assertThat(run.reason()).isEqualTo("Step 1 of 2 ended with exit code 4");
        assertThat(logOf(run)).doesNotContain("never");
        assertThat(resultsOf(run)).isEqualTo("report=partial\n");
    }

    @Test
    void preparesTheContainerInOrderAndAlwaysRunsBeforeCollect() throws Exception {
        String config = """
                version: 1
                hooks: { after_start: "echo 2 >> order", before_collect: "echo 4 >> order; exit 1" }
                workflows: { test: { steps: [{ run: "echo 3 >> order; exit 7" }], keep: { files: [order] } } }
                """;
        Run run = waitUntilOver(startProject("p", "s", "test", "local", Map.of(), archive(config,
                "{\"image\": \"" + IMAGE + "\", \"postCreateCommand\": [\"sh\", \"-c\", \"echo 1 >> order\"]}")));
        assertThat(run.reason()).isEqualTo("Step 1 of 1 ended with exit code 7");
        assertThat(resultsOf(run)).isEqualTo("order=1\n2\n3\n4\n");
    }

    @Test
    void doesNotStartTheStepsIfTheSetupFails() throws Exception {
        String config = "{version: 1, hooks: {after_start: exit 3}, workflows: {test: {steps: [{run: echo never-shown}]}}}";
        Run run = waitUntilOver(start(config, "test", Map.of()));
        assertThat(run.reason()).isEqualTo("after_start ended with exit code 3");
        assertThat(logOf(run)).doesNotContain("never-shown");
    }

    @Test
    void buildsTheProjectsImage() throws Exception {
        String unique = UUID.randomUUID().toString();
        Run run = waitUntilOver(startProject("p", "s", "test", "local", Map.of(), archive(workflow("cat /made"),
                "{\"build\": {\"args\": {\"TEXT\": \"" + unique + "\"}}}",
                Map.of(".devcontainer/Dockerfile", "FROM " + IMAGE + "\nARG TEXT\nRUN echo made-with-$TEXT > /made\n"))));
        assertThat(run.outcome()).as(logOf(run)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(logOf(run)).endsWith("made-with-" + unique + "\n");
    }

    @Test
    void installsTheProjectsFeaturesOnAnImageAndOnADockerfile() throws Exception {
        String unique = UUID.randomUUID().toString();
        var files = Map.of(
                ".devcontainer/tool/devcontainer-feature.json", """
                        {"id": "tool", "version": "1.0.0", "options": {"greeting": {"type": "string", "default": "hi"},
                          "unique": {"type": "string"}}, "dependsOn": {"./base": {}},
                         "containerEnv": {"TOOL_HOME": "/opt/tool", "PATH": "/opt/tool:${PATH}"}}""",
                ".devcontainer/tool/install.sh", """
                        #!/bin/sh
                        set -e
                        printf '#!/bin/sh\necho "%s %s"\n' "$(cat /opt/base)" "$GREETING $UNIQUE" > /opt/tool/tool
                        chmod 755 /opt/tool/tool
                        """,
                ".devcontainer/base/devcontainer-feature.json", "{\"id\": \"base\", \"version\": \"1.0.0\"}",
                ".devcontainer/base/install.sh", "#!/bin/sh\nmkdir -p /opt/tool && echo base > /opt/base\n",
                ".devcontainer/Dockerfile", "FROM " + IMAGE + "\nUSER nobody\nRUN true\n");
        for (String start : List.of("\"image\": \"" + IMAGE + "\"", "\"build\": {}")) {
            Run run = waitUntilOver(startProject("p", "s", "test", "local", Map.of(), archive(
                    workflow("tool && echo $TOOL_HOME"),
                    "{" + start + ", \"features\": {\"./tool\": {\"unique\": \"" + unique + "\"}}}", files)));
            assertThat(run.outcome()).as(logOf(run)).isEqualTo(Outcome.SUCCEEDED);
            assertThat(logOf(run)).contains("base hi " + unique + "\n/opt/tool\n");
        }
    }

    /** A script plays Claude Code. The real one is tested in tests/end-to-end.sh. */
    @Test
    void keepsWhatTheAiChangedAsAPatch() throws Exception {
        String config = """
                version: 1
                requests: { ai: true }
                workflows:
                  fix:
                    inputs: [issue]
                    steps: [{ agent: { spec: spec.md } }, { run: git log --oneline }]
                    keep: { branch: "epi/*" }
                """;
        approvals.approve("s-ai", List.of("use the AI, paid with your key"));
        String claude = """
                #!/bin/sh
                cat > prompt
                git add prompt && git commit -qm "the AI can commit too"
                echo changed > src/note.txt
                echo '{"type":"assistant","message":{"content":[{"type":"text","text":"I am on it"},{"type":"tool_use","name":"Bash","input":{"command":"make"}}]}}'
                echo '{"type":"result","is_error":false,"total_cost_usd":7}'
                """;
        Run run = waitUntilOver(startProject("with-ai", "s-ai", "fix", "local", Map.of("issue", "42"), archive(config,
                "{\"image\": \"alpine/git:latest\", \"containerEnv\": {\"PATH\": \"/workspace/bin:/usr/bin:/bin\"}}",
                Map.of("bin/claude", claude, "spec.md", "Do it."))));
        assertThat(run.outcome()).as(logOf(run)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(run.branch()).isEqualTo("epi/fix-" + run.id().toString().substring(0, 8));
        assertThat(logOf(run)).contains("I am on it\n> Bash: make\n");
        assertThat(new String(store.patch(run.id()).orElseThrow(), StandardCharsets.UTF_8))
                .contains("-a note\n+changed\n", "+++ b/prompt", "+Do it.", "+- issue: 42")
                .doesNotContain("bin/claude");
        // The gateway counts, and not what the container says about itself. 100,000 tokens in and 5,000 out.
        telemetry.record(run.id(), "claude-sonnet-5-6-20260101", false, new AiPrices.Tokens(100_000, 5_000, 0, 0, 0));
        internal.recordWarnings(new InternalController.Warnings(run.id(), Map.of("invisible text", 1), false));
        assertThat(telemetry.metrics()).contains(
                "epi_ai_tokens_total{model=\"claude-sonnet-5-6-20260101\",kind=\"input\"} 100000\n",
                "epi_ai_cost_dollars_total{model=\"claude-sonnet-5-6-20260101\"} 0.25",
                "epi_runs{runner=\"local\",state=\"DESTROYED\"}", "epi_prompt_warnings_total 1\n",
                "epi_runs_ended_total{outcome=\"SUCCEEDED\"}", "epi_starts_total ", "epi_start_seconds_total ");
        assertThat(costs.costs(1)).filteredOn(cost -> cost.source().equals("s-ai")).singleElement().satisfies(cost -> {
            assertThat(cost.aiCost()).isEqualByComparingTo("0.25");
            assertThat(cost.runs()).isEqualTo(1);
            // One CPU costs one dollar for each second here.
            assertThat(cost.containerCost().doubleValue()).isBetween((double) cost.seconds(), cost.seconds() + 1.0);
        });
    }

    @Test
    void refusesNewRunsOnceTheMonthIsTooExpensive() throws Exception {
        String config = workflow("true");
        Run run = waitUntilOver(start(config, "test", Map.of()));
        // 500 million tokens at $10 for each million
        telemetry.record(run.id(), "claude-sonnet-5-6", false, new AiPrices.Tokens(0, 500_000_000, 0, 0, 0));
        try {
            assertThatThrownBy(() -> start(config, "test", Map.of()))
                    .isInstanceOf(BadRequestException.class).hasMessageContaining("the limit is $5000");
        } finally {
            db.sql("delete from ai_usage where run_id = ?").param(run.id()).update();
        }
        assertThat(waitUntilOver(start(config, "test", Map.of())).outcome()).isEqualTo(Outcome.SUCCEEDED);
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

    /** Asks for a person between two steps, and shows in which container each step ran. */
    private static final String WAITING = """
            version: 1
            hooks: { after_start: "echo setup >> order" }
            workflows:
              test:
                inputs: [who]
                steps:
                  - run: echo "one $EPI_INPUT_WHO" >> order; ln -s order link; hostname > first
                  - wait: Look at the plan
                  - run: cat link; [ "$(hostname)" = "$(cat first)" ] && echo same-container || echo new-container
                keep: { files: [order], branch: "epi/*" }
            """;

    private Run startAndWaitForPause() throws Exception {
        Run run = startProject("p", "s", "test", "local", Map.of("who", "Ada"),
                archive(WAITING, "{\"image\": \"alpine/git:latest\"}"));
        waitFor(() -> stateOf(run) == RunState.PAUSED);
        assertThat(store.find(run.id()).orElseThrow().waitingFor()).isEqualTo("Look at the plan");
        assertThat(new String(store.patch(run.id()).orElseThrow(), StandardCharsets.UTF_8)).contains("+one Ada");
        return run;
    }

    private RunState stateOf(Run run) {
        return store.find(run.id()).orElseThrow().state();
    }

    @Test
    void aPausedRunGoesOnInItsContainer() throws Exception {
        Run run = startAndWaitForPause();
        runs.resume(run.id());
        Run over = waitUntilOver(run);
        assertThat(over.outcome()).as(logOf(run)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(over.waitingFor()).isNull();
        assertThat(logOf(run)).contains("same-container");
        assertThat(resultsOf(run)).isEqualTo("order=setup\none Ada\n");
        assertThat(home.resolve("saved")).isEmptyDirectory();
        assertThatThrownBy(() -> runs.resume(run.id())).hasMessageContaining("not paused");
    }

    @Test
    void aRunThatWaitsTooLongGoesOnInANewContainer() throws Exception {
        Run run = startAndWaitForPause();
        waitFor(() -> stateOf(run) == RunState.SAVED && !runs.isActive(run.id()));
        assertThat(docker.list()).isEmpty();
        cleanup.cleanUp(); // must leave it alone
        runs.resume(run.id());
        Run over = waitUntilOver(run);
        assertThat(over.outcome()).as(logOf(run)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(logOf(run)).contains("new-container");
        // The setup runs again, because it can also change what is outside the project's folder.
        assertThat(resultsOf(run)).isEqualTo("order=setup\none Ada\nsetup\n");
        assertThat(new String(store.patch(run.id()).orElseThrow(), StandardCharsets.UTF_8)).contains("+one Ada");
        assertThat(home.resolve("saved")).isEmptyDirectory();
    }

    @Test
    void aStoppedBackendSavesPausedRuns() throws Exception {
        Run run = startAndWaitForPause();
        runs.cancelAll();
        assertThat(stateOf(run)).isEqualTo(RunState.SAVED);
        runs.cancel(run.id());
        assertThat(waitUntilOver(run).outcome()).isEqualTo(Outcome.CANCELLED);
        assertThat(home.resolve("saved")).isEmptyDirectory();
    }

    @Test
    void aPauseOnRequestComesAfterTheCurrentStep() throws Exception {
        Run run = start(workflow("echo started; sleep 2; echo finished", "echo next"), "test", Map.of());
        waitFor(() -> logOf(run).contains("started\n"));
        runs.pause(run.id());
        waitFor(() -> stateOf(run) == RunState.PAUSED);
        assertThat(logOf(run)).contains("finished\n").doesNotContain("Step 2");
        runs.resume(run.id());
        assertThat(waitUntilOver(run).outcome()).isEqualTo(Outcome.SUCCEEDED);
    }

    @Test
    void failsClearlyWhenTheImageDoesNotExist() throws Exception {
        Run run = waitUntilOver(startProject("p", "s", "test", "local", Map.of(),
                archive(workflow("true"), "{\"image\": \"epi.invalid/none:1\"}")));
        assertThat(run.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.reason()).contains("epi.invalid/none:1");
    }

    @Test
    void limitsTheStoredLog() throws Exception {
        Run run = waitUntilOver(start(workflow("head -c 100000 /dev/zero | tr '\\0' x"), "test", Map.of()));
        assertThat(run.outcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(logOf(run).length()).isBetween(6144, 6600);
        assertThat(logOf(run)).contains("log is full");
    }

    @Test
    void cleansUpWhatADeadBackendLeftBehind() {
        // A run that no thread of this process knows, as after a crash, and a container without any run.
        Run abandoned = store.create(UUID.randomUUID(), "p", "s", "test", "local", null, RESOURCES, null);
        store.transition(abandoned.id(), RunState.PROVISIONING, null);
        docker.create(new ContainerSpec(abandoned.id(), IMAGE, 1, 64L << 20, Duration.ofMinutes(5), false, Map.of(), Map.of()));
        docker.create(new ContainerSpec(UUID.randomUUID(), IMAGE, 1, 64L << 20, Duration.ofMinutes(5), false, Map.of(), Map.of()));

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
        Run run = store.create(UUID.randomUUID(), "p", "s", "test", "local", null, RESOURCES, null);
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
        assertThatThrownBy(() -> startProject("p", "s", "test", "aws", Map.of(), archive(workflow("true"), "{}")))
                .hasMessageContaining("Available: local");
        assertThatThrownBy(() -> start(
                "{version: 1, requests: {network: [example.com]}, workflows: {test: {steps: [{run: a}]}}}", "test", Map.of()))
                .hasMessageContaining("need your approval");
        assertThatThrownBy(() -> startProject("p", "s", "test", "local", Map.of(), archive(workflow("true"),
                "{\"build\": {}}", Map.of(".devcontainer/Dockerfile", "FROM a\nadd http://127.0.0.1/ /x"))))
                .hasMessageContaining("ADD is not allowed");
        assertThatThrownBy(() -> start(
                "{version: 1, resources: {memory: 900gb}, workflows: {test: {steps: [{run: a}]}}}", "test", Map.of()))
                .hasMessageContaining("limit");
    }

    @Test
    void aTokenIsGoodForWhatWasGrantedUntilTheRunEnds() throws Exception {
        String config = """
                version: 1
                requests: { network: [one.test], secrets: [{ name: TOKEN, host: two.test }] }
                workflows: { test: { steps: [{ run: "echo $EPI_PROXY; echo $TOKEN; sleep 60" }] } }
                """;
        approvals.approve("s", List.of("use the secret TOKEN with two.test", "reach one.test"));
        Run run = start(config, "test", Map.of());
        waitFor(() -> logOf(run).contains("epi-secret-"));
        String token = logOf(run).replaceAll("(?s).*http://epi:(\\w+)@.*", "$1");
        String placeholder = logOf(run).replaceAll("(?s).*(epi-secret-\\w+).*", "$1");

        assertThat(gateway.authorizeHost(token, "one.test", 443)).isEqualTo(new Gateway.HostDecision(true, null, run.id(), Map.of()));
        assertThat(gateway.authorizeHost(token, "two.test", 443).secrets()).isEqualTo(Map.of(placeholder, "real-token"));
        db.sql("update runs set state = 'PROVISIONING' where id = ?").param(run.id()).update();
        assertThat(gateway.authorizeHost(token, "two.test", 443)).as("while the image is built")
                .isEqualTo(new Gateway.HostDecision(true, null, run.id(), Map.of()));
        db.sql("update runs set state = 'RUNNING' where id = ?").param(run.id()).update();
        assertThat(gateway.authorizeHost(token, "three.test", 443).allowed()).isFalse();
        assertThat(gateway.authorizeHost("wrong", "one.test", 443).allowed()).isFalse();
        assertThat(gateway.authorizeAi(token, "POST", "/v1/messages")).isEmpty(); // not requested
        assertThat(audit.of(run.id())).filteredOn(entry -> !entry.allowed())
                .extracting(Audit.Entry::target).containsExactly("three.test:443", "POST /v1/messages");
        assertThat(db.sql("select host from connections where run_id = ? and outcome = 'BLOCKED'").param(run.id())
                .query(String.class).list()).containsExactly("three.test");
        assertThat(db.sql("select error from ai_requests where run_id = ?").param(run.id()).query(String.class).list())
                .containsExactly("not_allowed");

        runs.cancel(run.id());
        waitUntilOver(run);
        assertThat(gateway.authorizeHost(token, "one.test", 443).allowed()).isFalse();
    }

    @Test
    void keepsTheInternalPortApart() throws Exception {
        String token = Files.readString(home.resolve("token"));
        assertThat(status("/internal/ai/authorize", token)).isEqualTo(404);
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:17700/v1/runs"))
                    .header("Authorization", "Bearer " + token).build();
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void onlyAnswersCallersWithTheToken() throws Exception {
        String token = Files.readString(home.resolve("token"));
        assertThat(status("/v1/runs", null)).isEqualTo(401);
        assertThat(status("/v1/runs", "wrong")).isEqualTo(401);
        assertThat(status("/v1/runs", token)).isEqualTo(200);
        assertThat(status("/v1/runs/" + UUID.randomUUID(), token)).isEqualTo(404);
        assertThat(Files.getPosixFilePermissions(home.resolve("token"))).hasSize(2);
        for (String path : List.of("/v1", "/assets", "/assets/../v1/runs", "/assets/x/../../v1/runs", "//v1/runs", "/;/v1/runs", "/error")) {
            assertThat(status(path, null)).as(path).isIn(400, 401);
        }
    }

    @Test
    void letsABrowserInOnce() throws Exception {
        String code = sessions.createCode();
        String session = sessions.redeem(code).orElseThrow();
        assertThat(sessions.redeem(code)).isEmpty();
        assertThat(sessions.redeem("")).isEmpty();
        assertThat(status("/v1/runs", session)).isEqualTo(200);
        sessions.end(session);
        assertThat(status("/v1/runs", session)).isEqualTo(401);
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
        return startProject("p", "s", workflow, "local", inputs, archive(epiYaml, "{\"image\": \"" + IMAGE + "\"}"));
    }

    private Run startProject(String name, String source, String workflow, String runner, Map<String, String> inputs,
            Path archive) {
        return runs.start(name, source, workflow, runner, inputs, archive, null);
    }

    private static Path archive(String epiYaml, String devContainer) throws IOException {
        return archive(epiYaml, devContainer, Map.of());
    }

    private static Path archive(String epiYaml, String devContainer, Map<String, String> more) throws IOException {
        Path file = Files.createTempFile("epi-test-", ".tar.gz");
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(Files.newOutputStream(file)))) {
            var files = new HashMap<>(more);
            files.putAll(Map.of(
                    ".epi/epi.yaml", epiYaml, ".devcontainer/devcontainer.json", devContainer, "src/note.txt", "a note\n"));
            for (var item : files.entrySet()) {
                byte[] content = item.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(item.getKey());
                entry.setSize(content.length);
                entry.setMode(0755);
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

    /**
     * Not while a container is being created: Docker then finishes that after the run looked for what to destroy.
     * Epi's regular cleanup finds it, but that is off in these tests.
     */
    private void cancelUnfinished() throws InterruptedException {
        for (Run run : store.unfinished()) {
            waitFor(() -> hasContainer(run) || !runs.isActive(run.id()));
            runs.cancel(run.id());
            waitFor(() -> !runs.isActive(run.id()));
        }
    }

    private boolean hasContainer(Run run) {
        RunState state = stateOf(run);
        return state != RunState.REQUESTED && state != RunState.PROVISIONING;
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

    @Test
    void savedConfigurationsAndChangedWorkspaces() throws Exception {
        var saved = new MachineSettings("https://git.test/shop.git", null, null, null, null, null, null, null);
        configurations.put("shop", configuration(saved, false));
        assertThat(configurations.all()).extracting(ConfigurationController.View::configuration).containsExactly(new ConfigurationController.Configuration(
                "shop", "https://git.test/shop.git", "", "local", 1800, false, "", List.of(), List.of(), false));
        configurations.put("shop", configuration(
                new MachineSettings("https://git.test/shop.git", "next", "local", 60L, true, null, List.of("grilling"), List.of("node:22")), false));
        assertThat(configurations.all()).extracting(ConfigurationController.View::configuration).containsExactly(new ConfigurationController.Configuration(
                "shop", "https://git.test/shop.git", "next", "local", 60, true, "", List.of("grilling"), List.of("node:22"), false));
        for (int i = 0; i < 20; i++) {
            configurations.all(); // each gives its connection to the database back
        }
        assertThatThrownBy(() -> configurations.put("Shop", configuration(saved, false))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> configurations.put("shop",
                configuration(new MachineSettings(saved.url(), null, "moon", null, null, null, null, null), false)))
                .hasMessageContaining("no runner 'moon'");
        configurations.delete("shop");
        assertThat(configurations.all()).isEmpty();
        assertThatThrownBy(() -> configurations.delete("shop")).hasMessageContaining("no configuration");

        workspaces.create("changed", saved);
        workspaces.change("changed", new MachineSettings(null, "next", null, null, true, null, null, null));
        assertThat(workspaces.view("changed")).satisfies(now -> {
            assertThat(now.branch()).isEqualTo("next");
            assertThat(now.root()).isTrue();
            assertThat(now.idleSeconds()).isEqualTo(1800);
            assertThat(now.skills()).isEmpty();
        });
        workspaces.change("changed", new MachineSettings(null, null, null, null, null, null, List.of("java-junit", "grilling"), null));
        workspaces.change("changed", new MachineSettings(null, "", null, null, null, null, null, null));
        assertThat(workspaces.view("changed").skills()).as("stay if nothing is said").containsExactly("grilling", "java-junit");
        workspaces.change("changed", new MachineSettings(null, null, null, null, null, null, List.of(), null));
        assertThat(workspaces.view("changed").skills()).isEmpty();
        workspaces.change("changed", new MachineSettings(null, null, null, null, null, null, null, List.of("java", "github")));
        workspaces.change("changed", new MachineSettings(null, "", null, null, null, null, null, null));
        assertThat(workspaces.view("changed").tools()).containsExactly("github", "java:25");
        assertThatThrownBy(() -> workspaces.change("changed",
                new MachineSettings(null, null, null, null, null, null, List.of("gone"), null))).hasMessageContaining("no skill 'gone'");
        assertThatThrownBy(() -> workspaces.change("changed", new MachineSettings(null, null, null, 1L, null, null, null, null)))
                .hasMessageContaining("idle time");
        assertThatThrownBy(() -> workspaces.change("changed", saved)).hasMessageContaining("can't be changed");
        workspaces.delete("changed");
    }

    private static ConfigurationController.NewConfiguration configuration(MachineSettings of, boolean prebuild) {
        return new ConfigurationController.NewConfiguration(of.url(), of.branch(), of.runner(), of.idleSeconds(), of.root(),
                of.model(), of.skills(), of.tools(), prebuild);
    }

    /** Prebuilt folders with real machines, and a repository that is only an archive. */
    private final class PrebuildSetup implements AutoCloseable {

        final MachineSettings settings = new MachineSettings("https://git.test/you/ready.git", null, null, null, null, null, null, null);
        volatile String commit = "a".repeat(40);
        volatile boolean gitIsDown;
        volatile String epiYaml = """
                version: 1
                resources: { memory: 64mb }
                hooks:
                  pre_init: echo init >>hooks.log
                  after_start: echo start >>hooks.log
                """;
        final Workspaces workspaces;
        final Prebuilds prebuilds;
        final ConfigurationController configurations;

        PrebuildSetup() {
            var git = new GitServer(secrets) {
                @Override
                String newestCommit(String url, String branch, UUID workspace) {
                    if (gitIsDown) {
                        throw new UnreachableException("git is down");
                    }
                    return commit;
                }

                @Override
                void download(String url, String commit, Path target, UUID workspace) {
                    write(target, Map.of());
                }

                @Override
                void copy(String url, String branch, Path target, UUID workspace) {
                    // No two clones are the same.
                    write(target, Map.of(".git/index", UUID.randomUUID().toString()));
                }
            };
            workspaces = new Workspaces(workspaceStore, store, runs, git, secrets, properties, check, models, skills, tools, prebuildStore);
            prebuilds = new Prebuilds(prebuildStore, workspaces, runs, store, git, db, Duration.ofDays(1), null);
            configurations = new ConfigurationController(db, runs, workspaces, models, skills, tools, prebuilds, prebuildStore);
        }

        private void write(Path target, Map<String, String> more) {
            try {
                var files = new HashMap<>(more);
                files.put(".devcontainer/Dockerfile", "FROM " + IMAGE + "\nRUN echo made-for-" + commit + "\n");
                Path project = archive(epiYaml, "{\"build\": {\"dockerfile\": \"Dockerfile\", \"context\": \"..\"}}", files);
                Files.move(project, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        void save(boolean prebuild) throws IOException {
            configurations.put("ready", configuration(settings, prebuild));
        }

        List<PrebuildStore.Prebuild> all() {
            return prebuildStore.of("ready");
        }

        /** The newest one once it is no longer being built, with its run over. */
        PrebuildStore.Prebuild finished() throws InterruptedException {
            waitFor(() -> !all().isEmpty() && all().getFirst().state() != PrebuildStore.State.BUILDING);
            waitFor(() -> store.unfinished().isEmpty());
            return all().getFirst();
        }

        void age(String interval) {
            db.sql("update prebuilds set at = at - interval '" + interval + "'").update();
        }

        /** Starts a new workspace and stops it again. @return its log, and what its hooks wrote */
        String firstStart() throws Exception {
            workspaces.create("fresh", settings);
            try {
                Run run = store.find(workspaces.start("fresh").run()).orElseThrow();
                waitFor(() -> stateOf(run) == RunState.RUNNING || stateOf(run) == RunState.DESTROYED);
                var hooks = new StringBuilder();
                docker.exec(docker.find(run.id()).orElseThrow(),
                        new dev.epi.runner.Command(List.of("cat", "hooks.log"), Map.of(), Duration.ofSeconds(20)),
                        (stream, data) -> hooks.append(new String(data, StandardCharsets.UTF_8)));
                workspaces.stop("fresh");
                waitUntilOver(run);
                return logOf(run) + "hooks: " + hooks.toString().replace("\n", " ");
            } finally {
                waitFor(() -> store.unfinished().isEmpty());
                workspaces.delete("fresh");
            }
        }

        long files() throws IOException {
            try (var files = Files.list(home.resolve("saved"))) {
                return files.filter(file -> file.getFileName().toString().startsWith("prebuilt-")).count();
            }
        }

        @Override
        public void close() throws Exception {
            if (!configurations.all().isEmpty()) {
                configurations.delete("ready");
            }
            cancelUnfinished();
            approvals.withdraw("https://git.test/you/ready");
        }
    }

    @Test
    void aNewWorkspaceStartsFromAPrebuiltFolderOnlyIfItFitsExactly() throws Exception {
        try (var setup = new PrebuildSetup()) {
            setup.save(true);
            var first = setup.finished();
            assertThat(first.state()).as(first.problem()).isEqualTo(PrebuildStore.State.READY);
            assertThat(first.gitCommit()).isEqualTo(setup.commit);
            assertThat(store.find(first.runId()).orElseThrow()).satisfies(run -> {
                assertThat(run.outcome()).isEqualTo(Outcome.SUCCEEDED);
                assertThat(run.cause()).isEqualTo("configuration ready");
            });
            assertThat(setup.firstStart()).contains("was prebuilt from the newest commit, aaaaaaaaaa")
                    .endsWith("hooks: init start start ")
                    .doesNotContain("Step 1/"); // the image is the same, whatever the hooks left in the folder
            assertThat(setup.files()).isEqualTo(1);

            setup.prebuilds.look();
            assertThat(setup.all()).containsExactly(first);

            // Another commit, and until it is prebuilt too, everything is as without.
            setup.commit = "b".repeat(40);
            assertThat(setup.firstStart()).contains("No prebuilt project folder is ready").endsWith("hooks: init start ");
            setup.prebuilds.look();
            var second = setup.finished();
            assertThat(second.gitCommit()).isEqualTo(setup.commit);
            assertThat(setup.all()).containsExactly(second);
            assertThat(setup.files()).isEqualTo(1);

            MachineSettings same = setup.settings.checked(runs.runners().keySet(), models, skills, tools);
            var taken = prebuildStore.take(same, setup.commit).orElseThrow();
            Files.delete(taken.file());
            assertThat(prebuildStore.take(same, "a".repeat(40))).isEmpty();
            assertThat(prebuildStore.take(new MachineSettings(same.url(), "next", "local", 60L, false, "", null, List.of()), setup.commit)).isEmpty();
            assertThat(prebuildStore.take(new MachineSettings(same.url(), "", "local", 60L, true, "", null, List.of()), setup.commit)).isEmpty();
            assertThat(prebuildStore.take(new MachineSettings(same.url(), "", "aws", 60L, false, "", null, List.of()), setup.commit)).isEmpty();
            assertThat(prebuildStore.take(new MachineSettings(same.url(), "", "local", 60L, false, "", null, List.of("go")), setup.commit)).isEmpty();
        }
    }

    /** Answers with what it was asked. At /socket it says back whatever comes, as an app with a WebSocket might. */
    private static final String APP = """
            cr=$(printf '\\r')
            read -r method path version
            asked="$method $path"
            length=0
            while read -r line && line=${line%"$cr"} && [ -n "$line" ]; do
              asked="$asked
            $line"
              case $line in Content-Length:*) length=${line#*: } ;; esac
            done
            case $path in
              /socket) printf 'HTTP/1.1 101 Switching Protocols\\r\\nConnection: Upgrade\\r\\nUpgrade: websocket\\r\\n\\r\\n'; exec cat ;;
              /broken) printf 'HTTP/1.1 200 OK\\r\\nContent-Type: application/json\\r\\nContent-Length: 100\\r\\n\\r\\nhalf'; exit ;;
              /empty) printf 'HTTP/1.1 404 Not Found\\r\\nContent-Length: 0\\r\\n\\r\\n'; exit ;;
            esac
            printf 'HTTP/1.1 200 OK\\r\\nSet-Cookie: epi-preview=evil\\r\\nSet-Cookie: theirs=1\\r\\nConnection: close\\r\\n\\r\\n'
            echo "$asked"
            head -c "$length"
            """;

    /** Sends a request as it is, and reads the whole answer. */
    private String raw(String host, String request, String... headers) throws IOException {
        try (var socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(20_000);
            String[] parts = request.split("\n", 2);
            String body = parts.length > 1 ? parts[1] : "";
            String head = parts[0] + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nConnection: close\r\n"
                    + (body.isEmpty() ? "" : "Content-Length: " + body.length() + "\r\n")
                    + List.of(headers).stream().map(line -> line + "\r\n").collect(Collectors.joining()) + "\r\n" + body;
            socket.getOutputStream().write(head.getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String openPreview(String token, String name) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/workspaces/" + name + "/previews"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"port\": 8080}")).build();
        try (var client = HttpClient.newHttpClient()) {
            String answer = client.send(request, HttpResponse.BodyHandlers.ofString()).body();
            String start = "{\"url\":\"http://8080-" + name + ".localhost:" + port;
            assertThat(answer).startsWith(start);
            return answer.substring(start.length(), answer.length() - 2);
        }
    }

    private static String cookieOf(String answer) {
        assertThat(answer).startsWith("HTTP/1.1 303").contains("Location: /\r\n", "; HttpOnly; SameSite=Lax");
        return answer.replaceFirst("(?s).*Set-Cookie: (epi-preview=[0-9a-f]{64});.*", "Cookie: a=1; $1; b=2");
    }

    @Test
    void anAppInAWorkspaceIsShownOnlyToWhoOpenedItFromEpi() throws Exception {
        String host = "8080-fresh.localhost";
        try (var setup = new PrebuildSetup()) {
            setup.workspaces.create("fresh", setup.settings);
            Run run = store.find(setup.workspaces.start("fresh").run()).orElseThrow();
            waitFor(() -> stateOf(run) == RunState.RUNNING || stateOf(run) == RunState.DESTROYED);
            String container = docker.find(run.id()).orElseThrow();
            String token = Files.readString(home.resolve("token"));
            assertThat(raw("127.0.0.1", "GET /v1/workspaces/fresh/ports", "Authorization: Bearer " + token)).endsWith("[]");

            String session = sessions.create();
            String link = openPreview(session, "fresh");
            assertThat(raw("8081-fresh.localhost", "GET " + link)).startsWith("HTTP/1.1 401");
            assertThat(raw(host, "GET " + link)).as("used up by the wrong address").startsWith("HTTP/1.1 401");
            link = openPreview(session, "fresh");
            String cookie = cookieOf(raw(host, "GET " + link));
            assertThat(raw(host, "GET " + link)).startsWith("HTTP/1.1 401");
            assertThat(raw(host, "GET /", cookie)).startsWith("HTTP/1.1 502").contains("No web app answers on port 8080");

            docker.exec(container, dev.epi.runner.Command.shell("printf '%s' \"$APP\" >app.sh; "
                    + "nc -lk -p 8080 -e sh app.sh >/dev/null 2>&1 &", Map.of("APP", APP), Duration.ofSeconds(20)), (stream, data) -> {});
            waitFor(() -> docker.ports(container).equals(List.of(8080)));

            String answer = raw(host, "POST /a%2Fb/v1/runs?x[]=1&y=%zz\na body", cookie, "X-Own: yes");
            assertThat(answer).startsWith("HTTP/1.1 200").contains("POST /a%2Fb/v1/runs?x[]=1&y=%zz\n",
                            "Host: " + host + ":" + port, "X-Own: yes", "Cookie: a=1; b=2\n", "Set-Cookie: theirs=1", "a body")
                    .doesNotContain("evil", "epi-preview", "Content-Security-Policy");
            assertThat(raw(host, "PUT /form\na=b", cookie, "Content-Type: application/x-www-form-urlencoded")).contains("a=b");
            assertThat(raw(host, "GET /empty", cookie)).startsWith("HTTP/1.1 404").endsWith("\r\n\r\n");
            assertThat(raw(host, "HEAD /", cookie)).startsWith("HTTP/1.1 200").endsWith("\r\n\r\n");
            assertThat(raw(host, "GET /broken", cookie)).endsWith("half");

            // Nobody else gets in, and what lets one in opens nothing else.
            assertThat(raw(host, "GET /")).startsWith("HTTP/1.1 401").doesNotContain("Host:");
            assertThat(raw(host, "GET /", "Authorization: Bearer " + token)).startsWith("HTTP/1.1 401");
            assertThat(raw(host, "GET /", "Cookie: epi-preview=" + "0".repeat(64))).startsWith("HTTP/1.1 401");
            assertThat(raw("8081-fresh.localhost", "GET /", cookie)).startsWith("HTTP/1.1 401");
            assertThat(raw("8080-other.localhost", "GET /", cookie)).startsWith("HTTP/1.1 401");
            for (String none : List.of("fresh.localhost", "a.8080-fresh.localhost", "0-fresh.localhost", "x.LOCALHOST")) {
                assertThat(raw(none, "GET /", "Authorization: Bearer " + token)).as(none).startsWith("HTTP/1.1 404");
            }
            assertThat(raw("127.0.0.1", "GET /v1/runs", cookie)).startsWith("HTTP/1.1 401");
            assertThat(raw("127.0.0.1", "POST /v1/workspaces/fresh/previews\n{\"port\": 7070}",
                    "Authorization: Bearer " + token, "Content-Type: application/json"))
                    .startsWith("HTTP/1.1 400").contains("can't be previewed");

            try (var socket = new java.net.Socket("127.0.0.1", port)) {
                socket.setSoTimeout(20_000);
                socket.getOutputStream().write(("GET /socket HTTP/1.1\r\nHost: " + host + ":" + port + "\r\n" + cookie
                        + "\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                var received = new StringBuilder();
                while (!received.toString().endsWith("\r\n\r\n")) {
                    received.append((char) socket.getInputStream().read());
                }
                assertThat(received).startsWith("HTTP/1.1 101").containsIgnoringCase("Upgrade: websocket");
                for (String text : List.of("one", "two")) {
                    socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
                    assertThat(socket.getInputStream().readNBytes(3)).asString().isEqualTo(text);
                }
                docker.exec(container, dev.epi.runner.Command.shell("pkill cat", Map.of(), Duration.ofSeconds(20)),
                        (stream, data) -> {});
                assertThat(socket.getInputStream().read()).as("the app has ended it").isEqualTo(-1);
            }

            // It ends with the session that opened it.
            sessions.end(session);
            assertThat(raw(host, "GET /", cookie)).startsWith("HTTP/1.1 401");
            cookie = cookieOf(raw(host, "GET " + openPreview(token, "fresh")));
            assertThat(raw(host, "GET /", cookie)).startsWith("HTTP/1.1 200");

            setup.workspaces.stop("fresh");
            waitUntilOver(run);
            assertThat(raw(host, "GET /", cookie)).startsWith("HTTP/1.1 503").contains("not running");
            setup.workspaces.delete("fresh");
            setup.workspaces.create("fresh", setup.settings);
            assertThat(raw(host, "GET /", cookie)).as("another workspace with the name").startsWith("HTTP/1.1 401");
            setup.workspaces.delete("fresh");
        }
    }

    @Test
    void theEditorReadsAndWritesTheFilesOfARunningWorkspace() throws Exception {
        try (var setup = new PrebuildSetup()) {
            setup.workspaces.create("edited", setup.settings);
            String allowed = "Authorization: Bearer " + Files.readString(home.resolve("token"));
            String files = "POST /v1/workspaces/edited/files/";
            assertThat(raw("127.0.0.1", files + "read\n{}", allowed)).startsWith("HTTP/1.1 400").contains("edited is not running");
            Run run = store.find(setup.workspaces.start("edited").run()).orElseThrow();
            waitFor(() -> stateOf(run) == RunState.RUNNING || stateOf(run) == RunState.DESTROYED);

            assertThat(raw("127.0.0.1", files + "read\n{\"path\": \"hooks.log\"}")).startsWith("HTTP/1.1 401");
            String read = raw("127.0.0.1", files + "read\n{\"path\": \"hooks.log\"}", allowed);
            assertThat(read).startsWith("HTTP/1.1 200").contains("Content-Type: application/json", "\"text\":\"init\\nstart\\n\"");
            String version = read.replaceFirst("(?s).*\"version\":\"([0-9a-f]{64})\".*", "$1");
            String write = files + "write\n{\"path\": \"hooks.log\", \"text\": \"mine\", \"version\": \"" + version + "\"}";
            assertThat(raw("127.0.0.1", write, allowed)).contains("\"version\":\"");
            assertThat(raw("127.0.0.1", write, allowed)).as("another version by now").contains("{\"conflict\":true}");

            assertThat(raw("127.0.0.1", files + "read\n{\"path\": \"../etc/passwd\"}", allowed))
                    .startsWith("HTTP/1.1 400").contains("not a path in the project folder");
            assertThat(raw("127.0.0.1", files + "READ\n{}", allowed)).startsWith("HTTP/1.1 400").contains("no action");
            assertThat(raw("127.0.0.1", files + "read\nnot json", allowed)).startsWith("HTTP/1.1 400");

            // A page that only looks for news does not keep the machine running.
            WorkspaceSession session = runs.machine(run.id()).orElseThrow().session();
            Thread.sleep(1100);
            raw("127.0.0.1", files + "look?used=false\n{\"files\": [\"hooks.log\"]}", allowed);
            assertThat(session.unused()).isGreaterThan(Duration.ofSeconds(1));
            raw("127.0.0.1", files + "look\n{}", allowed);
            assertThat(session.unused()).isLessThan(Duration.ofSeconds(1));

            setup.workspaces.stop("edited");
            waitUntilOver(run);
            setup.workspaces.delete("edited");
        }
    }

    @Test
    void aPrebuiltFolderIsRenewedBeforeItIsTooOldAndRemovedWhenNobodyWantsIt() throws Exception {
        try (var setup = new PrebuildSetup()) {
            setup.save(true);
            var first = setup.finished();
            MachineSettings same = setup.settings.checked(runs.runners().keySet(), models, skills, tools);

            setup.age("17 hours");
            setup.prebuilds.look();
            assertThat(setup.all()).hasSize(1);
            setup.age("2 hours");
            setup.prebuilds.look();
            assertThat(setup.all()).extracting(PrebuildStore.Prebuild::state)
                    .containsExactly(PrebuildStore.State.BUILDING, PrebuildStore.State.READY);
            Files.delete(prebuildStore.take(same, setup.commit).orElseThrow().file()); // still good meanwhile
            assertThatThrownBy(() -> setup.prebuilds.build("ready")).hasMessageContaining("being built already");
            var second = setup.finished();
            assertThat(second.id()).isNotEqualTo(first.id());
            assertThat(setup.all()).hasSize(1);

            setup.age("25 hours");
            assertThat(setup.all().getFirst().state()).isEqualTo(PrebuildStore.State.EXPIRED);
            assertThat(prebuildStore.take(same, setup.commit)).isEmpty();

            // Turned off while one is being built.
            setup.epiYaml = setup.epiYaml.replace("echo start", "sleep 60; echo start");
            Run run = setup.prebuilds.build("ready");
            waitFor(() -> hasContainer(run));
            setup.save(false);
            assertThat(waitUntilOver(run).outcome()).isEqualTo(Outcome.CANCELLED);
            assertThat(setup.all()).isEmpty();
            assertThat(setup.files()).isZero();
            assertThatThrownBy(() -> setup.prebuilds.build("ready")).hasMessageContaining("Turn them on first");
        }
    }

    @Test
    void whatCantBePrebuiltIsSaidAndNotTriedAgainAtOnce() throws Exception {
        try (var setup = new PrebuildSetup()) {
            String good = setup.epiYaml;
            setup.save(true);
            assertThat(setup.finished().state()).isEqualTo(PrebuildStore.State.READY);

            setup.commit = "c".repeat(40);
            setup.epiYaml = good.replace("echo start", "exit 3; echo start");
            setup.prebuilds.look();
            var failed = setup.finished();
            assertThat(failed.state()).isEqualTo(PrebuildStore.State.FAILED);
            assertThat(failed.problem()).contains("after_start", "exit code 3");
            assertThat(setup.files()).isEqualTo(1); // the one for the commit before, which is not used
            assertThat(prebuildStore.take(setup.settings.checked(runs.runners().keySet(), models, skills, tools), setup.commit)).isEmpty();
            setup.prebuilds.look();
            assertThat(setup.all().getFirst()).isEqualTo(failed);
            db.sql("update prebuilds set at = now() - interval '61 minutes' where not ready").update();
            setup.prebuilds.look();
            assertThat(setup.finished().id()).isNotEqualTo(failed.id());

            // It asks for more, and nobody is there to approve it.
            setup.commit = "d".repeat(40);
            setup.epiYaml = good + "requests: { network: [one.test] }\n";
            setup.prebuilds.look();
            assertThat(setup.all().getFirst()).satisfies(newest -> {
                assertThat(newest.problem()).contains("need your approval");
                assertThat(newest.runId()).isNull();
                assertThat(newest.gitCommit()).isEqualTo(setup.commit);
            });
            assertThat(setup.all()).hasSize(2);
            assertThatThrownBy(() -> setup.save(true)).isInstanceOf(Approvals.ApprovalNeededException.class);

            // Being offline for a while is no news.
            var before = setup.all();
            setup.gitIsDown = true;
            setup.commit = "e".repeat(40);
            setup.prebuilds.look();
            assertThat(setup.all()).isEqualTo(before);

            // What a crash left behind.
            Files.writeString(home.resolve("saved/prebuilt-left.part"), "x");
            prebuildStore.cleanUp();
            assertThat(setup.all()).extracting(PrebuildStore.Prebuild::state).containsExactly(PrebuildStore.State.READY);
            assertThat(setup.files()).isEqualTo(1);
        }
    }

    @Test
    void theVaultKeepsSecretsEncryptedAndTheWorkspacesOwnComesFirst() {
        workspaces.create("vaulted", new MachineSettings("https://git.test/vaulted.git", null, null, null, null, null, null, null));
        UUID own = workspaces.id("vaulted");
        vault.put(null, "TOKEN", "for-all-of-them");
        vault.put(own, "TOKEN", " only-for-this-one ");

        assertThat(secrets.find("TOKEN", own)).contains("only-for-this-one");
        assertThat(secrets.find("TOKEN", null)).contains("for-all-of-them");
        assertThat(secrets.vaultValues(own)).containsExactlyInAnyOrder("for-all-of-them", "only-for-this-one");
        assertThat(vault.list(own)).extracting(Vault.Entry::name).containsExactly("TOKEN");
        assertThat(db.sql("select string_agg(encode(sealed, 'escape'), ' ') from vault_secrets").query(String.class).single())
                .doesNotContain("for-all", "only-for");

        // A value that was moved to another row is refused.
        db.sql("update vault_secrets set name = 'OTHER' where workspace_id is null").update();
        assertThatThrownBy(() -> vault.find(null, "OTHER")).hasMessageContaining("can't be read");

        db.sql("delete from vault_secrets where workspace_id is null").update();
        assertThat(secrets.find("TOKEN", null)).contains("real-token"); // what the file has
        workspaces.delete("vaulted");
        assertThat(vault.list(own)).isEmpty();
    }

    @Test
    void theCheckSaysEverythingAtOnce() throws Exception {
        var result = check.check("c", archive("""
                version: 1
                resources: { cpu: 99 }
                requests: { ai: true, network: [one.test], secrets: [{ name: NOT_THERE, host: two.test }] }
                workflows:
                  fix: { steps: [{ agent: { spec: gone.md, model: nobody } }], keep: { branch: "a b" } }
                """, "{\"build\": {}, \"postAttachCommand\": \"x\"}", Map.of(".mcp.json", """
                {"mcpServers": {"a": {"url": "https://one.test/mcp"}, "b": {"url": "https://three.test/mcp"},
                                "c": {"command": "x"}, "d": {"url": "${ADDRESS}"}}}""")), false, List.of(), List.of());
        assertThat(result.problems()).satisfiesExactlyInAnyOrder(
                problem -> assertThat(problem).isEqualTo("The project has no .devcontainer/Dockerfile"),
                problem -> assertThat(problem).contains("resources.cpu"),
                problem -> assertThat(problem).contains("branch name"),
                problem -> assertThat(problem).contains("no model 'nobody'"),
                problem -> assertThat(problem).contains("gone.md, which does not exist"));
        assertThat(result.warnings()).satisfiesExactlyInAnyOrder(
                warning -> assertThat(warning).contains("postAttachCommand"),
                warning -> assertThat(warning).contains("NOT_THERE is missing"),
                warning -> assertThat(warning).contains("'b'", "three.test"));
        assertThat(result.requests()).hasSize(3);
        assertThat(result.workflows()).containsExactly("fix");

        var broken = check.check("c", archive("nonsense: 1", "{", Map.of(".mcp.json", "{")), false, List.of(), List.of());
        assertThat(broken.problems()).anyMatch(problem -> problem.startsWith(".epi/epi.yaml: "))
                .anyMatch(problem -> problem.startsWith(".devcontainer/devcontainer.json: "))
                .anyMatch(problem -> problem.startsWith(".mcp.json: "));
    }

    @Test
    void theCheckWarnsAboutTickedSkillsThatClashOrThatNobodyUses() throws Exception {
        Path project = archive("version: 1", "{\"image\": \"x\"}", Map.of(".claude/skills/grilling/SKILL.md", "theirs"));
        assertThat(check.check("c", project, false, List.of(), List.of()).warnings()).isEmpty();
        assertThat(check.check("c", project, false, List.of("grilling", "java-junit"), List.of()).warnings()).satisfiesExactly(
                warning -> assertThat(warning).contains("does not ask for the AI"),
                warning -> assertThat(warning).contains(".claude/skills/grilling/SKILL.md"));
    }

    @Test
    void skillsOfTheirOwnRepositoryCanBeTickedUntilTheyAreGone() throws Exception {
        String text = "---\nname: java\ndescription: >\n  How we\n  write Java\n---\nWith care: %s\n";
        var files = new HashMap<String, String>(Map.of(
                ".claude/skills/our-java/SKILL.md", text.formatted("one"),
                ".claude/skills/our-java/more/SKILL.md", "belongs to it",
                "old/our-java/SKILL.md", text.formatted("another"),
                "skills/grilling/SKILL.md", text.formatted("ours"),
                "skills/loads/SKILL.md", text.formatted("!`date`"),
                "SKILL.md", "about the repository"));
        files.put(".agents/skills/grilling/SKILL.md", files.get("skills/grilling/SKILL.md"));
        var git = new GitServer(secrets) {
            String commit = "1".repeat(40);

            @Override
            String newestCommit(String url, String branch, UUID workspace) {
                return commit;
            }

            @Override
            void download(String url, String commit, Path target, UUID workspace) {
                try {
                    Files.move(archive("version: 1", "{}", files), target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };
        var sources = new SkillSources(skillSources, skills, new Projects(git, runs));
        String url = "https://github.com/you/skills.git";
        assertThatThrownBy(() -> sources.put("superpowers", url, null)).hasMessageContaining("is taken");
        assertThatThrownBy(() -> sources.put("Ours", url, null)).isInstanceOf(BadRequestException.class);

        SkillSources.View added = sources.put("ours", url, null);
        assertThat(added.skills()).containsExactly("ours:grilling", "ours:our-java");
        assertThat(added.leftOut()).extracting(SkillSourceStore.LeftOut::path).containsExactly("old/our-java", "skills/loads");
        assertThat(skills.all().get(1)).satisfies(skill -> {
            assertThat(skill.description()).isEqualTo("How we write Java");
            assertThat(skill.url()).isEqualTo("https://github.com/you/skills/tree/" + git.commit + "/.claude/skills/our-java");
        });
        assertThat(skills.ticked(List.of("ours:our-java")).files()).containsKeys("skills/ours/skills/our-java/SKILL.md",
                "skills/ours/skills/our-java/more/SKILL.md");
        assertThat(check.check("c", archive("version: 1\nrequests: { ai: true }", "{\"image\": \"x\"}",
                Map.of(".claude/skills/our-java/SKILL.md", "")), false, List.of("ours:grilling", "ours:our-java", "grilling"), List.of())
                .warnings()).anyMatch(warning -> warning.contains("Two ticked skills have the name grilling"))
                .anyMatch(warning -> warning.contains(".claude/skills/our-java/SKILL.md"));

        workspaces.create("with-ours", new MachineSettings("https://git.test/you/x", null, null, null, null, null,
                List.of("ours:our-java", "grilling"), null));
        assertThat(workspaces.view("with-ours").skills()).containsExactly("ours:our-java", "grilling");
        assertThatThrownBy(() -> sources.delete("ours")).hasMessageContaining("ticked in the workspace with-ours");
        files.remove(".claude/skills/our-java/SKILL.md");
        files.remove(".claude/skills/our-java/more/SKILL.md");
        files.remove("old/our-java/SKILL.md");
        assertThat(sources.all()).singleElement().satisfies(source -> assertThat(source.skills()).as("copied").hasSize(2));
        assertThat(sources.look("ours").news()).as("the same commit").isNull();
        assertThatThrownBy(() -> sources.news("ours")).hasMessageContaining("nothing new");
        git.commit = "2".repeat(40);
        files.put("skills/grilling/SKILL.md", text.formatted("ours\nand more"));
        files.remove(".agents/skills/grilling/SKILL.md");
        files.put("skills/fresh/SKILL.md", text.formatted("new"));
        sources.lookAtAll();
        assertThat(sources.all()).singleElement().satisfies(source -> {
            assertThat(source.gitCommit()).as("only looked at").isEqualTo("1".repeat(40));
            assertThat(source.news().changed()).extracting(SkillSources.ChangeView::name, SkillSources.ChangeView::kind).containsExactly(
                    org.assertj.core.groups.Tuple.tuple("ours:fresh", SkillChanges.Kind.ADDED),
                    org.assertj.core.groups.Tuple.tuple("ours:grilling", SkillChanges.Kind.CHANGED),
                    org.assertj.core.groups.Tuple.tuple("ours:our-java", SkillChanges.Kind.REMOVED));
        });
        assertThat(sources.news("ours").changes().get(1).diff()).startsWith("diff SKILL.md\n@@ ").contains("\n+and more\n", "\n With care: ours\n")
                .doesNotContain("\n-");
        files.put("skills/our-java/SKILL.md", text.formatted("!`date`"));
        git.commit = "3".repeat(40);
        sources.look("ours");
        assertThat(sources.news("ours").changes().get(2).reason()).contains("carried out on loading");
        assertThatThrownBy(() -> sources.update("ours", "2".repeat(40))).hasMessageContaining("Look at them again");
        assertThat(sources.update("ours", "3".repeat(40))).satisfies(updated -> {
            assertThat(updated.news()).isNull();
            assertThat(updated.skills()).containsExactly("ours:fresh", "ours:grilling");
        });
        files.remove("skills/fresh/SKILL.md");
        files.remove("skills/our-java/SKILL.md");
        git.commit = "2".repeat(40);
        assertThat(sources.update("ours", null).gone()).containsExactly("ours:our-java in the workspace with-ours");
        assertThat(sources.all()).singleElement().satisfies(source -> assertThat(source.gitCommit()).isEqualTo(git.commit));
        assertThatThrownBy(() -> skills.ticked(List.of("ours:our-java"))).hasMessageContaining("in your skill sources");

        files.clear();
        git.commit = "4".repeat(40);
        sources.lookAtAll();
        assertThat(sources.all()).singleElement().satisfies(source -> assertThat(source.newsProblem()).contains("no skills"));
        assertThatThrownBy(() -> sources.update("ours", null)).hasMessageContaining("There are no skills in this repository");
        assertThat(sources.all()).as("nothing changed").singleElement().satisfies(source -> assertThat(source.skills()).hasSize(1));
        workspaces.delete("with-ours");
        sources.delete("ours");
        assertThat(sources.all()).isEmpty();
        assertThatThrownBy(() -> sources.delete("ours")).hasMessageContaining("no skill source");
    }

    @Test
    void whatATickedToolNeedsIsAllowedWithoutAnotherApproval() throws Exception {
        try (var setup = new PrebuildSetup()) {
            setup.epiYaml = "version: 1\nresources: { memory: 64mb }\n";
            setup.workspaces.create("ticked", new MachineSettings(setup.settings.url(), null, null, null, null, null, null,
                    List.of("github")));
            assertThatThrownBy(() -> setup.workspaces.start("ticked")).hasMessageContaining("GH_TOKEN is missing");
            vault.put(workspaces.id("ticked"), "GH_TOKEN", "a-real-token");
            setup.epiYaml += "requests: { network: [one.test] }\n";
            assertThatThrownBy(() -> setup.workspaces.start("ticked"))
                    .isInstanceOfSatisfying(Approvals.ApprovalNeededException.class,
                            e -> assertThat(e.requests()).as("only what the project asks for").containsExactly("reach one.test"));
            setup.workspaces.delete("ticked");
        }
        Path project = archive("version: 1", "{\"image\": \"x\"}", Map.of());
        var result = check.check("c", project, false, List.of("grilling"), List.of("claude-code", "github"));
        assertThat(result.requests()).isEmpty();
        assertThat(result.warnings()).singleElement().asString().contains("GH_TOKEN is missing");
    }

    @Test
    void aWorkspaceHasItsTickedSkillsOutsideOfItsFolder() throws Exception {
        try (var setup = new PrebuildSetup()) {
            setup.epiYaml = "version: 1\nresources: { memory: 64mb }\nrequests: { ai: true }\n";
            approvals.approve("https://git.test/you/ready", new EpiConfig.Requests(true, List.of(), List.of()).describe());
            setup.workspaces.create("fresh", new MachineSettings(setup.settings.url(), null, null, null, null, null,
                    List.of("systematic-debugging", "grilling"), null));
            Run run = store.find(setup.workspaces.start("fresh").run()).orElseThrow();
            waitFor(() -> stateOf(run) == RunState.RUNNING || stateOf(run) == RunState.DESTROYED);
            var shown = new StringBuffer();
            docker.exec(docker.find(run.id()).orElseThrow(), dev.epi.runner.Command.shell("""
                    echo "$CLAUDE_CODE_PLUGIN_DIRS"; echo "$OPENCODE_CONFIG_CONTENT"
                    cd /epi/files/skills; ls */skills; ls -l superpowers/skills/*/find-polluter.sh
                    echo x 2>/dev/null >>superpowers/skills/systematic-debugging/SKILL.md || echo read-only
                    ls -A /workspace""", Map.of(), Duration.ofSeconds(20)),
                    (stream, data) -> shown.append(new String(data, StandardCharsets.UTF_8)));
            assertThat(shown).contains("/epi/files/skills/mattpocock:/epi/files/skills/superpowers\n",
                    "\"skills\":{\"paths\":[\"/epi/files/skills/mattpocock/skills\",\"/epi/files/skills/superpowers/skills\"]}",
                    "mattpocock/skills:\ngrilling\n", "superpowers/skills:\nsystematic-debugging\n", "-rwxr-xr-x", "read-only\n")
                    .doesNotContain(".claude\n");
            setup.workspaces.stop("fresh");
            waitUntilOver(run);
            setup.workspaces.delete("fresh");
        }
    }

    @Test
    void theExamplesPassTheCheck() throws Exception {
        for (String example : List.of("config-repo", "hello")) {
            Path folder = Path.of("../../examples", example);
            var more = new HashMap<String, String>();
            Path dockerfile = folder.resolve(".devcontainer/Dockerfile");
            if (Files.exists(dockerfile)) {
                more.put(".devcontainer/Dockerfile", Files.readString(dockerfile));
            }
            var result = check.check("c", archive(Files.readString(folder.resolve(".epi/epi.yaml")),
                    Files.readString(folder.resolve(".devcontainer/devcontainer.json")), more), false, List.of(), List.of());
            assertThat(result.problems()).as(example).isEmpty();
            assertThat(result.warnings()).as(example).isEmpty();
        }
    }

    /** Waits for the web address that alerts go to, or for a model, which both are only an HTTP server. */
    private static com.sun.net.httpserver.HttpServer server(List<String> received, int status, String answer) throws IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(exchange.getRequestURI() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private void forgetHealth() {
        db.sql("delete from outages").update();
        db.sql("delete from alerts where scope like 'health %'").update();
        db.sql("update installation set checked_at = null, checked_since = null").update();
    }

    private List<Alerts.Alert> healthAlerts() {
        return alerts.all().stream().filter(alert -> alert.text().startsWith("Epi has a problem: Thing")
                || alert.text().startsWith("Epi had a problem that is over: ") || alert.text().startsWith("Epi: the problem is over: ")).toList();
    }

    @Test
    void aBrokenPartOfEpiRaisesOneAlertAndIsRememberedUntilItWorksAgain() {
        var broken = new java.util.concurrent.atomic.AtomicReference<String>();
        var part = new HealthParts.Part("thing", "Thing", "Nothing works without it.", () -> {
            if (broken.get() != null) {
                throw new IOException(broken.get());
            }
        });
        var other = new HealthParts.Part("other", "Other", "", () -> {});
        var health = new Health(List.of(part, other), outages, alerts, Duration.ofMinutes(1), Duration.ofSeconds(5));
        forgetHealth();
        try {
            health.look();
            assertThat(health.report().ok()).isTrue();

            broken.set("It is gone");
            health.look();
            assertThat(health.report().ok()).isFalse();
            assertThat(health.report().parts()).extracting(Health.Status::problem).containsExactly("It is gone", null);
            assertThat(healthAlerts()).as("once can be chance").isEmpty();
            health.look();
            broken.set("It is still gone");
            health.look();
            assertThat(healthAlerts()).singleElement().satisfies(alert -> {
                assertThat(alert.text()).isEqualTo("Epi has a problem: Thing. It is gone. Nothing works without it.");
                assertThat(alert.seen()).isFalse();
            });
            var since = java.time.Instant.now().minusSeconds(3600);
            assertThat(outages.since(since)).singleElement().satisfies(outage -> assertThat(outage.endedAt()).isNull());

            broken.set(null);
            health.look();
            assertThat(health.report().ok()).isTrue();
            // The good news goes only to the web address, and the bad news is gone from the app.
            assertThat(healthAlerts()).hasSize(2).allMatch(Alerts.Alert::seen);
            assertThat(outages.since(since)).singleElement().satisfies(outage -> assertThat(outage.endedAt()).isNotNull());

            broken.set("It is gone");
            health.look();
            broken.set(null);
            health.look();
            assertThat(outages.since(since)).as("a single failure").hasSize(1);
        } finally {
            forgetHealth();
        }
    }

    @Test
    void anOutageOfTheDatabaseIsWrittenDownAfterwards() {
        var broken = new java.util.concurrent.atomic.AtomicBoolean(true);
        var release = new java.util.concurrent.CountDownLatch(1);
        var database = new HealthParts.Part("database", "Database", "", () -> {
            if (broken.get()) {
                release.await(); // it hangs
            }
        });
        var health = new Health(List.of(database), outages, alerts, Duration.ofMinutes(1), Duration.ofMillis(200));
        forgetHealth();
        try {
            health.look();
            health.look();
            assertThat(health.report().parts().getFirst().problem()).isEqualTo("It does not answer");
            assertThat(outages.checkedSince()).as("nothing can be stored now").isNull();
            broken.set(false);
            release.countDown();
            waitFor(() -> {
                health.look();
                return health.report().ok();
            });
            assertThat(healthAlerts()).singleElement().satisfies(alert ->
                    assertThat(alert.text()).startsWith("Epi had a problem that is over: Database. It does not answer. It lasted "));
            assertThat(outages.since(java.time.Instant.EPOCH)).singleElement()
                    .satisfies(outage -> assertThat(outage.endedAt()).isAfter(outage.startedAt()));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            forgetHealth();
        }
    }

    @Test
    void timeInWhichEpiDidNotRunIsNotCountedAsWorking() {
        var now = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var patience = Duration.ofMinutes(2);
        forgetHealth();
        try {
            outages.lookedAt(now.minusSeconds(7200), null, patience);
            outages.begin("thing", now.minusSeconds(7300), "It is gone");
            outages.lookedAt(now.minusSeconds(7100), now.minusSeconds(7200), patience);
            // Epi stops here, and starts again two hours later.
            outages.lookedAt(now, null, patience);
            assertThat(outages.since(now.minusSeconds(9000))).extracting(OutageStore.Outage::part, OutageStore.Outage::endedAt)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple("thing", now.minusSeconds(7100)),
                            org.assertj.core.groups.Tuple.tuple(OutageStore.EPI, now));
            assertThat(outages.checkedSince()).isEqualTo(now.minusSeconds(7200));
        } finally {
            forgetHealth();
        }
    }

    @Test
    void triesThePartsOfEpi() throws Exception {
        var parts = healthParts.all().stream().collect(Collectors.toMap(HealthParts.Part::name, HealthParts.Part::attempt));
        assertThat(parts).containsOnlyKeys("database", "runner-local", "proxy", "ai", "obfuscator", "answers", "disk", "starts");
        for (String name : List.of("database", "runner-local", "disk")) {
            parts.get(name).run();
        }
        // Here only containers that sleep play the gateway.
        for (String name : List.of("proxy", "ai", "obfuscator")) {
            assertThatThrownBy(() -> parts.get(name).run()).as(name).hasMessage("It is not running");
        }

        for (int i = 0; i < 3; i++) {
            Run run = store.create(UUID.randomUUID(), "p", "s-health", "test", "local", null, RESOURCES, null);
            store.transition(run.id(), RunState.FAILED, "no image " + i);
            store.transition(run.id(), RunState.DESTROYED, null);
        }
        assertThatThrownBy(() -> parts.get("starts").run()).hasMessage("The last 3 could not start. The newest: no image 2");
        Run good = waitUntilOver(start(workflow("exit 1"), "test", Map.of()));
        assertThat(good.outcome()).isEqualTo(Outcome.FAILED);
        parts.get("starts").run(); // it failed, but it did start
    }

    private UUID endedRun() {
        UUID run = store.create(UUID.randomUUID(), "p", "s-traffic", "test", "local", null, RESOURCES, null).id();
        store.transition(run, RunState.FAILED, "only for its measurements");
        store.transition(run, RunState.DESTROYED, null);
        return run;
    }

    private static Traffic.AiRequest answered(UUID run, String model, long first, long answer, Map<String, Integer> hidden) {
        return new Traffic.AiRequest(run, model, false, true, 200, null, null, 4, first, answer, 100, hidden, 0);
    }

    private static Traffic.AiRequest failed(UUID run, Traffic.By by, String error) {
        return new Traffic.AiRequest(run, "m-fails", false, true, 529, by, error, 4, null, null, 0, Map.of(), 1);
    }

    @Test
    void measuresWhatGoesThroughTheGateway() throws Exception {
        db.sql("delete from ai_requests").update();
        db.sql("delete from connections").update();
        UUID run = endedRun();
        try {
            var nothing = traffics.traffic(1, "UTC", null);
            assertThat(nothing.ai()).isEqualTo(TrafficController.Asked.NOTHING);
            assertThat(nothing.connectP95()).isNull();

            for (int i = 1; i <= 100; i++) {
                traffic.record(answered(run, "m-works", i * 10, i * 10 + 1000, i <= 10 ? Map.of("EMAIL", 2) : Map.of()));
            }
            traffic.record(failed(run, Traffic.By.PROVIDER, "overloaded_error"));
            traffic.record(failed(run, Traffic.By.PROVIDER, "overloaded_error"));
            traffic.record(failed(run, Traffic.By.EPI, "prompt_injection"));
            traffic.record(failed(run, Traffic.By.CALLER, "stopped"));
            traffic.record(failed(UUID.randomUUID(), Traffic.By.EPI, "of a run that is gone"));

            var view = traffics.traffic(1, "Europe/Madrid", null);
            var ai = view.ai();
            assertThat(List.of(ai.requests(), ai.answered(), ai.failed(), ai.refused(), ai.stopped(), ai.hidden(), ai.suspicious()))
                    .containsExactly(104L, 100L, 2L, 1L, 1L, 10L, 4L);
            assertThat(ai.first().p50()).isEqualTo(505);
            assertThat(ai.first().p95()).isCloseTo(950, org.assertj.core.data.Offset.offset(1.0));
            assertThat(ai.epi().p99()).isEqualTo(4);
            assertThat(ai.tokensPerSecond()).isEqualTo(100);
            assertThat(view.slots()).hasSize(24);
            assertThat(view.slots().stream().mapToLong(slot -> slot.ai().requests()).sum()).isEqualTo(104);
            assertThat(view.models()).extracting(TrafficController.OfModel::model).containsExactly("m-works", "m-fails");
            assertThat(view.failures().getFirst()).satisfies(failure -> {
                assertThat(failure.error()).isEqualTo("overloaded_error");
                assertThat(failure.times()).isEqualTo(2);
            });
            assertThat(view.hidden()).containsExactly(new TrafficController.Hidden("EMAIL", 10, 20));

            for (int i = 0; i < 95; i++) {
                traffic.record(List.of(new Traffic.Connected(run, "one.test", 15, null)));
            }
            traffic.record(java.util.Collections.nCopies(5, new Traffic.Connected(run, "one.test", 700, null)));
            traffic.record(List.of(new Traffic.Connected(run, "one.test", null, "unreachable"),
                    new Traffic.Connected(UUID.randomUUID(), "gone.test", 1, null)));
            traffic.blocked(run, "evil.test");
            view = traffics.traffic(30, "Asia/Kolkata", null);
            assertThat(view.network()).isEqualTo(new TrafficController.Connections(100, 1, 1));
            assertThat(view.slots().stream().mapToLong(slot -> slot.network().opened()).sum()).isEqualTo(100);
            assertThat(view.connectP95()).isEqualTo(20);
            assertThat(view.hosts()).containsExactly(new TrafficController.Host("one.test", 100, 0, 1, "unreachable", 20),
                    new TrafficController.Host("evil.test", 0, 1, 0, null, null));

            assertThat(telemetry.metrics()).contains("epi_ai_results_total{model=\"(others)\",result=\"PROVIDER\"} 2",
                    "epi_ai_first_seconds_bucket{le=\"0.5\"} 50", "epi_ai_first_seconds_bucket{le=\"+Inf\"} 100",
                    "epi_ai_first_seconds_sum 50.5", "epi_ai_first_seconds_count 100",
                    "epi_gateway_results_total{result=\"BLOCKED\"} 1");
        } finally {
            db.sql("delete from ai_requests").update();
            db.sql("delete from connections").update();
        }
    }

    @Test
    void aContainerCanNotFillTheDatabaseWithMeasurements() {
        UUID run = endedRun();
        db.sql("""
                insert into ai_requests (run_id, model, own, message, status, epi_ms, output_tokens, hidden, signs)
                select ?, 'm', false, true, 200, 1, 1, '{}', 0 from generate_series(1, 10000)
                """).param(run).update();
        traffic.record(answered(run, "one too many", 1, 1, Map.of()));
        assertThat(db.sql("select count(*) from ai_requests where run_id = ?").param(run).query(Long.class).single()).isEqualTo(10_000);
        for (int i = 0; i < 1010; i++) {
            traffic.blocked(run, "host" + i);
        }
        assertThat(db.sql("select count(distinct host) from connections where run_id = ?").param(run).query(Long.class).single())
                .isEqualTo(1001);
        assertThat(db.sql("select times from connections where run_id = ? and host = '(others)'").param(run).query(Long.class).single())
                .isEqualTo(10);
        db.sql("delete from ai_requests").update();
        db.sql("delete from connections").update();
    }

    @Test
    void theAnswersOfTheAiHaveAProblemWhenTheNewestAllFailed() throws Exception {
        db.sql("delete from ai_requests").update();
        var answers = healthParts.all().stream().filter(part -> part.name().equals("answers")).findFirst().orElseThrow().attempt();
        UUID run = endedRun();
        traffic.record(answered(run, "m", 1, 1, Map.of()));
        for (int i = 0; i < 4; i++) {
            traffic.record(failed(run, Traffic.By.PROVIDER, "status_500"));
        }
        traffic.record(failed(run, Traffic.By.EPI, "prompt_injection"));
        traffic.record(new Traffic.AiRequest(run, "m", false, true, 400, Traffic.By.PROVIDER, "invalid_request_error", 1, null, 5L, 0, Map.of(), 0));
        answers.run(); // one of the newest 5 that the provider got was good
        traffic.record(failed(run, Traffic.By.PROVIDER, "overloaded_error"));
        assertThatThrownBy(answers::run).hasMessage("The last 5 AI requests failed. The newest: overloaded_error");
        db.sql("update ai_requests set at = at - interval '1 hour'").update();
        answers.run();
        db.sql("delete from ai_requests").update();
    }

    @Test
    void warnsBeforeAMachineIsFullAndRemembersWhatItUsed() {
        long gb = 1L << 30;
        UUID run = endedRun();
        var start = java.time.Instant.now().minusSeconds(120);
        java.util.function.Supplier<List<String>> said = () -> alerts.all().stream()
                .filter(alert -> !alert.seen() && alert.text().contains("s-traffic") || alert.text().contains("the run test of p"))
                .filter(alert -> !alert.seen()).map(Alerts.Alert::text).toList();
        db.sql("delete from alerts").update();
        machineUsage.record(run, "c", false, new Consumption(1000, gb, 4 * gb, 5, 95 * gb, 100 * gb), start);
        assertThat(said.get()).as("the computer's own disk, and programs that ended before").isEmpty();
        for (int i = 1; i <= 4; i++) {
            machineUsage.record(run, "c", false, new Consumption(1000 + i * 15_000, 37 * gb / 10, 4 * gb, 5, 1, 2), start.plusSeconds(30 * i));
            assertThat(said.get()).hasSize(i < 3 ? 0 : 1);
        }
        assertThat(said.get().getFirst()).contains("the run test of p uses 92% of its 4 GB of memory");
        machineUsage.record(run, "c", true, new Consumption(100_000, gb, 4 * gb, 6, 95 * gb, 100 * gb), start.plusSeconds(150));
        assertThat(said.get()).hasSize(2).anyMatch(text -> text.contains("was ended, because the memory of 4 GB was full"))
                .anyMatch(text -> text.contains("the disk of the run test of p is 95% full"));

        var view = usages.ofRun(run, 1);
        assertThat(view.now().memoryBytes()).isEqualTo(gb);
        assertThat(view.now().ownDisk()).isTrue();
        assertThat(view.slots()).hasSizeBetween(10, 11);
        assertThat(view.slots()).anySatisfy(slot -> assertThat(slot.cpu()).isEqualTo(0.5));
        assertThat(view.slots().getFirst().cpu()).isNull();
        assertThat(usages.ofRun(run, 168).slots()).hasSize(10);
        assertThat(usages.ofRun(endedRun(), 1).now()).isNull();
        assertThatThrownBy(() -> usages.ofRun(run, 0)).hasMessageContaining("between 1 and 168");

        machineUsage.look(); // the run is over, so what was nearly full is gone
        assertThat(said.get()).singleElement().asString().contains("was ended, because");
        db.sql("delete from alerts").update();
    }

    @Test
    void asksEveryContainerWhatItUses() throws Exception {
        Run run = start(workflow("echo started; sleep 60"), "test", Map.of());
        waitFor(() -> logOf(run).contains("started\n"));
        machineUsage.look();
        var now = usages.ofRun(run.id(), 1).now();
        assertThat(now.memoryBytes()).isBetween(1L, now.memoryLimitBytes());
        assertThat(now.memoryLimitBytes()).isEqualTo(
                db.sql("select memory_bytes from runs where id = ?").param(run.id()).query(Long.class).single());
        assertThat(now.diskTotalBytes()).isPositive();
        assertThat(telemetry.metrics()).contains("epi_container_memory_bytes{run=\"" + run.id());
        runs.cancel(run.id());
        waitUntilOver(run);
    }

    @Test
    void theHistoryHasEveryHourOrDay() throws Exception {
        Run run = waitUntilOver(start(workflow("exit 3"), "test", Map.of()));
        var day = healthController.history(1, "Europe/Madrid");
        assertThat(day.slots()).hasSize(24);
        assertThat(day.slots().stream().mapToLong(HealthController.Slot::failed).sum()).isPositive();
        assertThat(day.slots().stream().mapToInt(HealthController.Slot::atOnce).max().orElseThrow()).isPositive();
        assertThat(day.startSeconds()).isPositive();
        assertThat(day.failures().getFirst()).satisfies(failure -> {
            assertThat(failure.run()).isEqualTo(run.id());
            assertThat(failure.reason()).isEqualTo("Step 1 of 1 ended with exit code 3");
        });
        var month = healthController.history(30, "Asia/Kolkata");
        assertThat(month.slots()).hasSize(30);
        assertThat(month.slots().getLast().from().atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalTime())
                .isEqualTo(java.time.LocalTime.MIDNIGHT);
        assertThatThrownBy(() -> healthController.history(1, "Nowhere")).hasMessageContaining("time zone");
        assertThatThrownBy(() -> healthController.history(1000, "UTC")).hasMessageContaining("between 1 and 90");

        var at = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var first = new HealthController.Span(at, at.plusSeconds(10));
        var next = new HealthController.Span(at.plusSeconds(10), at.plusSeconds(20));
        var beside = new HealthController.Span(at.plusSeconds(15), at.plusSeconds(30));
        assertThat(HealthController.atOnce(List.of(first, next), at, at.plusSeconds(60))).isOne();
        assertThat(HealthController.atOnce(List.of(first, next, beside), at, at.plusSeconds(60))).isEqualTo(2);
        assertThat(HealthController.atOnce(List.of(first, next, beside), at.plusSeconds(20), at.plusSeconds(60))).isOne();
    }

    @Test
    void budgetsAlertOnceForEachStepAndCanStop() throws Exception {
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var hook = server(received, 200, "ok");
        workspaces.create("spender", new MachineSettings("https://git.test/s.git", null, null, null, null, null, null, null));
        UUID own = workspaces.id("spender");
        Run run = store.create(UUID.randomUUID(), "spender", "s", "workspace", "local", null, RESOURCES, null);
        store.setWorkspace(run.id(), own);
        // A million tokens for $10. Another run's costs don't count for this workspace.
        Runnable spendTen = () -> telemetry.record(run.id(), "claude-sonnet-5-6", false, new AiPrices.Tokens(0, 1_000_000, 0, 0, 0));
        try {
            assertThatThrownBy(alerts::sendTest).hasMessageContaining("EPI_ALERT_WEBHOOK");
            budgets.put(own, new java.math.BigDecimal("40"), false);
            spendTen.run();
            budgets.raiseAlerts();
            assertThat(alerts.all()).noneMatch(alert -> alert.text().contains("spender"));

            spendTen.run();
            vault.put(null, Alerts.WEBHOOK, "http://127.0.0.1:" + hook.getAddress().getPort() + "/hook");
            budgets.raiseAlerts();
            budgets.raiseAlerts(); // says nothing new
            assertThat(received).filteredOn(text -> text.contains("spender")).singleElement().asString()
                    .startsWith("/hook {\"text\":\"Epi: the workspace spender has used 50% of this month's budget");

            spendTen.run();
            spendTen.run(); // from 50% to 100%: one alert, not two
            budgets.raiseAlerts();
            assertThat(received).filteredOn(text -> text.contains("spender")).hasSize(2).last().asString()
                    .contains("used 100%", "Nothing is stopped");
            assertThat(budgets.whatIsUsedUp(own)).isEmpty();

            budgets.put(own, new java.math.BigDecimal("40"), true);
            assertThatThrownBy(() -> budgets.check(own)).hasMessageContaining("budget of $40.00 for spender is used up");
            assertThat(budgets.whatIsUsedUp(null)).isEmpty();
            budgets.check(null);
            budgets.put(own, new java.math.BigDecimal("50"), true); // more money, so alerts start again
            assertThat(alerts.all()).allMatch(Alerts.Alert::seen); // the old ones are no longer true
            budgets.raiseAlerts();
            assertThat(received).filteredOn(text -> text.contains("spender")).hasSize(3).last().asString().contains("used 80%");
            assertThat(budgets.whatIsUsedUp(own)).isEmpty();
            budgets.put(own, new java.math.BigDecimal("40"), true); // back to an amount that had its alert before
            budgets.raiseAlerts();
            assertThat(received).filteredOn(text -> text.contains("spender")).hasSize(4).last().asString().contains("used 100%");
            budgets.put(own, new java.math.BigDecimal("50"), true);

            // What can't be sent is kept, says why without the address, and is sent later.
            hook.stop(0);
            spendTen.run();
            budgets.raiseAlerts();
            assertThat(alerts.all().getFirst()).satisfies(alert -> {
                assertThat(alert.sentAt()).isNull();
                assertThat(alert.problem()).contains("does not answer").doesNotContain("127.0.0.1");
                assertThat(alert.seen()).isFalse();
            });
            alerts.markSeen(alerts.all().getFirst().id());
            assertThat(alerts.all()).allMatch(Alerts.Alert::seen);
            assertThatThrownBy(() -> budgets.put(own, java.math.BigDecimal.ZERO, false)).isInstanceOf(BadRequestException.class);
        } finally {
            hook.stop(0);
            vault.delete(null, Alerts.WEBHOOK);
            db.sql("delete from ai_usage where run_id = ?").param(run.id()).update();
            cleanup.cleanUp();
            workspaces.delete("spender");
        }
        assertThat(budgets.all()).singleElement().matches(Budgets.Budget::fixed); // it went with its workspace
    }

    @Test
    void sendsEachAiRequestWhereItMayGo() throws Exception {
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var ollama = server(received, 200, "{\"content\": [{\"type\": \"text\", \"text\": \"ready\"}]}");
        String url = "http://localhost:" + ollama.getAddress().getPort();
        models.put(new Models.Model("qwen", url + "/v1/", "qwen3-coder:30b", 64_000));
        Run paid = store.create(UUID.randomUUID(), "p", "s", "test", "local", null, RESOURCES, null);
        Run local = store.create(UUID.randomUUID(), "p", "s", "test", "local", null, RESOURCES, null);
        var ai = new EpiConfig.Requests(true, List.of(), List.of());
        try {
            assertThat(models.find("qwen").orElseThrow().url()).isEqualTo(url);
            assertThat(models.test("qwen").text()).isEqualTo("ready");
            assertThat(received.getFirst()).startsWith("/v1/messages ").contains("\"model\":\"qwen3-coder:30b\"");

            var environment = gateway.open(paid.id(), ai, new Gateway.Ai("", false)).environment();
            assertThat(environment).doesNotContainKey("ANTHROPIC_MODEL");
            assertThat(environment.get("OPENCODE_CONFIG_CONTENT")).contains("[\"anthropic\",\"epi\"]");
            var own = gateway.open(local.id(), ai, new Gateway.Ai("qwen", true)).environment();
            assertThat(own).containsEntry("ANTHROPIC_MODEL", "qwen").containsEntry("ANTHROPIC_DEFAULT_HAIKU_MODEL", "qwen")
                    .containsEntry("CLAUDE_CODE_MAX_CONTEXT_TOKENS", "64000");
            assertThat(own.get("OPENCODE_CONFIG_CONTENT")).contains("\"model\":\"epi/qwen\"", "\"enabled_providers\":[\"epi\"]");

            // The person's own model has another address than here, where "localhost" is a container.
            var there = new Models.Route("http://127.0.0.1:" + ollama.getAddress().getPort(), "qwen3-coder:30b", "qwen", null);
            assertThat(models.route(paid.id(), "qwen")).isEqualTo(there);
            assertThat(models.route(local.id(), "qwen")).isEqualTo(there);
            assertThat(models.route(paid.id(), "claude-opus-5-6")).isEqualTo(Models.Route.PROVIDER);
            assertThat(models.route(local.id(), "claude-opus-5-6").refused()).contains("only your own models");
            assertThat(models.route(UUID.randomUUID(), "claude-opus-5-6").refused()).isNotNull();

            // A budget that is used up stops what costs money, and nothing else.
            telemetry.record(paid.id(), "claude-sonnet-5-6", false, new AiPrices.Tokens(0, 1_000_000, 0, 0, 0));
            telemetry.record(paid.id(), "qwen", true, new AiPrices.Tokens(0, 1_000_000, 0, 0, 0));
            assertThat(costs.spentThisMonth(null)).isGreaterThanOrEqualTo(new java.math.BigDecimal("10"));
            assertThat(db.sql("select dollars from ai_usage where model = 'qwen'").query(java.math.BigDecimal.class).single())
                    .isZero();
            budgets.put(null, java.math.BigDecimal.ONE, true);
            assertThat(models.route(paid.id(), "claude-opus-5-6").refused()).contains("is used up");
            assertThat(models.route(paid.id(), "qwen")).isEqualTo(there);

            assertThatThrownBy(() -> models.checkedChoice("llama")).hasMessageContaining("Yours are: qwen");
            assertThat(models.checkedChoice(" claude-opus-5-6 ")).isEqualTo("claude-opus-5-6");
            assertThatThrownBy(() -> models.put(new Models.Model("claude-x", url, "m", 64_000))).hasMessageContaining("claude-");
            for (String wrong : List.of("ollama", "file:///etc/passwd", "http://a:b@host", "http://host/?q")) {
                assertThatThrownBy(() -> models.put(new Models.Model("x", wrong, "m", 64_000))).hasMessageContaining("address");
            }
            ollama.stop(0);
            assertThatThrownBy(() -> models.test("qwen")).hasMessageContaining("does not answer");
        } finally {
            ollama.stop(0);
            budgets.delete(null);
            db.sql("delete from ai_usage where run_id = ?").param(paid.id()).update();
            models.delete("qwen");
            cleanup.cleanUp();
        }
    }

    /** Scripts play the AI programs. Each says which model it was told to use. */
    @Test
    void eachStepCanHaveItsOwnProgramAndModel() throws Exception {
        String config = """
                version: 1
                requests: { ai: true }
                workflows:
                  mixed:
                    steps:
                      - agent: { spec: spec.md, model: qwen, program: opencode }
                      - agent: { spec: spec.md, model: claude-opus-5-6 }
                      - agent: { spec: spec.md }
                  own:
                    steps: [{ agent: { spec: spec.md, model: qwen } }]
                """;
        var files = Map.of("spec.md", "Do it.",
                "bin/claude", "#!/bin/sh\ncat >/dev/null; echo \"claude got <$ANTHROPIC_MODEL>\"\n",
                "bin/opencode", """
                        #!/bin/sh
                        cat >/dev/null
                        case $OPENCODE_CONFIG_CONTENT in *'"model":"epi/qwen"'*) echo opencode got qwen; esac
                        echo '{"type":"tool_use","part":{"tool":"read","state":{"input":{"filePath":"a.txt"}}}}'
                        echo '{"type":"text","part":{"text":"Done"}}'
                        echo '{"type":"error","error":{"name":"APIError","data":{"message":"no more"}}}'
                        """);
        String container = "{\"image\": \"" + IMAGE + "\", \"containerEnv\": {\"PATH\": \"/workspace/bin:/usr/bin:/bin\"}}";
        approvals.approve("s-models", List.of("use the AI, paid with your key"));
        assertThatThrownBy(() -> startProject("p", "s-models", "own", "local", Map.of(), archive(config, container, files)))
                .hasMessageContaining("no model 'qwen'");
        models.put(new Models.Model("qwen", "http://localhost:11434", "qwen3-coder:30b", 64_000));
        String secretsBefore = Files.readString(home.resolve("secrets"));
        try {
            Run mixed = waitUntilOver(startProject("p", "s-models", "mixed", "local", Map.of(), archive(config, container, files)));
            assertThat(mixed.outcome()).as(logOf(mixed)).isEqualTo(Outcome.SUCCEEDED);
            assertThat(logOf(mixed)).contains("opencode got qwen\n> read: a.txt\nDone\nThe AI stopped: no more\n",
                    "claude got <claude-opus-5-6>\n", "claude got <>\n");

            // Without the provider's key, only what doesn't need it runs.
            Files.writeString(home.resolve("secrets"), "TOKEN = real-token\n");
            assertThatThrownBy(() -> startProject("p", "s-models", "mixed", "local", Map.of(), archive(config, container, files)))
                    .hasMessageContaining("ANTHROPIC_API_KEY is missing");
            Run own = waitUntilOver(startProject("p", "s-models", "own", "local", Map.of(), archive(config, container, files)));
            assertThat(logOf(own)).contains("claude got <qwen>\n");
            assertThat(db.sql("select local_only from run_grants where run_id = ?").param(own.id()).query(Boolean.class).single())
                    .isTrue();
        } finally {
            Files.writeString(home.resolve("secrets"), secretsBefore);
            models.delete("qwen");
        }
    }

    /** Triggers with the real runs, a repository that is only an archive, and an HTTP server that plays GitHub. */
    private final class TriggerSetup implements AutoCloseable {

        private static final String URL = "https://github.test/you/shop.git";

        final Map<String, String> issues = new java.util.concurrent.ConcurrentSkipListMap<>();
        final Map<String, String> pulls = new java.util.concurrent.ConcurrentSkipListMap<>();
        final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> commits = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile int refuse;
        volatile boolean gitIsDown;
        volatile String epiYaml = """
                version: 1
                workflows: { fix: { inputs: [text], steps: [{ run: 'echo "got <$EPI_INPUT_TEXT>"' }] }, slow: { steps: [{ run: sleep 60 }] } }
                """;
        final com.sun.net.httpserver.HttpServer server;
        final Triggers triggers;

        TriggerSetup() throws IOException {
            server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/repos/you/shop/", exchange -> {
                String path = exchange.getRequestURI().getPath().substring("/repos/you/shop/".length());
                Map<String, String> from = path.startsWith("issues") ? issues : pulls;
                String etag = "\"" + from.hashCode() + "\"";
                boolean same = etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
                asked.add(exchange.getRequestURI() + (same ? " same" : ""));
                exchange.getResponseHeaders().add("ETag", etag);
                if (refuse != 0) {
                    exchange.getResponseHeaders().add("X-RateLimit-Remaining", refuse == 403 ? "0" : "1");
                    exchange.getResponseHeaders().add("X-RateLimit-Reset", "4102444800");
                }
                String one = path.replaceFirst("\\w+/?", "");
                byte[] body = (one.isEmpty() ? "[" + String.join(",", from.values()) + "]" : from.get(one)).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(refuse != 0 ? refuse : same ? 304 : 200, same || refuse != 0 ? -1 : body.length);
                if (!same && refuse == 0) {
                    exchange.getResponseBody().write(body);
                }
                exchange.close();
            });
            server.start();
            var git = new GitServer(secrets) {
                @Override
                String newestCommit(String url, String branch) {
                    if (gitIsDown) {
                        throw new UnreachableException("git is down");
                    }
                    return "0".repeat(40);
                }

                @Override
                void download(String url, String commit, Path target) {
                    commits.add(commit);
                    try {
                        Path project = archive(epiYaml, "{\"image\": \"" + IMAGE + "\"}");
                        Files.move(project, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            };
            var gitHub = new GitHub(secrets) {
                @Override
                String api(URI repository) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            triggers = new Triggers(triggerStore, store, new Projects(git, runs), gitHub, alerts, Duration.ofMinutes(1), 3, null);
        }

        void save(Trigger.Event event, String workflow, String input, String schedule, String label) throws IOException {
            triggers.save("t", new Triggers.Settings(event, URL, null, workflow, null,
                    input == null ? null : Map.of("text", input), schedule, null, label));
        }

        static String issue(int number, String author, String more) {
            return "{\"number\": " + number + ", \"title\": \"$(id) {body}\", \"body\": null, \"user\": {\"login\": \"ada\"},"
                    + " \"html_url\": \"u\", \"author_association\": \"" + author + "\"" + more + "}";
        }

        static String pull(int number, String commit, String more) {
            return issue(number, "MEMBER", ", \"head\": {\"sha\": \"" + commit + "\", \"ref\": \"work\"}, \"base\": {\"ref\": \"main\"}" + more);
        }

        /** As if the time for it had come. */
        void look() {
            db.sql("update triggers set next_at = now() - interval '1 day'").update();
            triggers.look();
        }

        Triggers.View view() {
            return triggers.all().getFirst();
        }

        /** Each as "item state", the oldest first. */
        List<String> items() {
            return view().newest().reversed().stream().map(each -> each.item() + " " + each.state()).toList();
        }

        long alertsAbout(String text) {
            return alerts.all().stream().filter(alert -> !alert.seen() && alert.text().contains(text)).count();
        }

        @Override
        public void close() throws Exception {
            server.stop(0);
            cancelUnfinished();
            db.sql("delete from triggers").update();
            db.sql("delete from alerts where scope like 'trigger %'").update();
        }
    }

    @Test
    void aTriggerStartsOnceForEachNewIssueOfSomebodyWhoBelongsToTheRepository() throws Exception {
        try (var setup = new TriggerSetup()) {
            setup.issues.put("1", TriggerSetup.issue(1, "OWNER", ""));
            setup.save(Trigger.Event.ISSUE, "fix", "{number}: {title}, {body}", null, "epi now");
            assertThat(setup.asked.getFirst()).contains("/issues?", "state=open", "&labels=epi+now");
            setup.look();
            assertThat(setup.items()).isEmpty(); // it was there before

            setup.issues.put("2", TriggerSetup.issue(2, "OWNER", ""));
            setup.issues.put("3", TriggerSetup.issue(3, "CONTRIBUTOR", ""));
            setup.issues.put("4", TriggerSetup.issue(4, "OWNER", ", \"pull_request\": {}"));
            setup.look();
            assertThat(setup.items()).containsExactlyInAnyOrder("2 STARTED", "3 SKIPPED");
            UUID id = setup.view().newest().stream().filter(item -> item.runId() != null).findFirst().orElseThrow().runId();
            Run run = waitUntilOver(store.find(id).orElseThrow());
            assertThat(logOf(run)).contains("got <2: $(id) {body}, >\n");
            assertThat(run.cause()).isEqualTo("trigger t, issue 2");
            assertThat(run.source()).isEqualTo("https://github.test/you/shop");

            setup.look();
            assertThat(setup.asked.getLast()).endsWith(" same");
            setup.issues.put("2", TriggerSetup.issue(2, "OWNER", ", \"changed\": 1"));
            setup.look();
            assertThat(setup.view().newest()).hasSize(2);

            // A person can start it for one that did not start by itself.
            assertThat(store.find(setup.triggers.start("t", 3L).id()).orElseThrow().cause()).endsWith("issue 3");
            assertThat(setup.items()).contains("3 STARTED");
            assertThatThrownBy(() -> setup.triggers.start("t", 4L)).hasMessageContaining("is a pull request");
            assertThatThrownBy(() -> setup.triggers.start("t", null)).hasMessageContaining("which number");
        }
    }

    @Test
    void aTriggerStartsForEachNewCommitOfAPullRequestButNotForDrafts() throws Exception {
        String first = "1".repeat(40);
        String second = "2".repeat(40);
        try (var setup = new TriggerSetup()) {
            setup.pulls.put("7", TriggerSetup.pull(7, first, ""));
            setup.save(Trigger.Event.PULL_REQUEST, "fix", "{branch} into {base}", null, "Review");
            String label = ", \"labels\": [{\"name\": \"review\"}]";
            setup.pulls.put("7", TriggerSetup.pull(7, first, label));
            setup.pulls.put("8", TriggerSetup.pull(8, first, label + ", \"draft\": true"));
            setup.look();
            assertThat(setup.items()).containsExactly("7@" + first + " STARTED"); // it got the label since
            setup.pulls.put("7", TriggerSetup.pull(7, second, label));
            setup.look();
            assertThat(setup.items()).containsExactly("7@" + first + " STARTED", "7@" + second + " STARTED");
            assertThat(setup.commits).endsWith(first, second); // the workflow is the pull request's own
            Run run = waitUntilOver(store.find(setup.view().newest().getFirst().runId()).orElseThrow());
            assertThat(logOf(run)).contains("got <work into main>");
        }
    }

    @Test
    void aTriggerStopsAtItsLimitAndSaysWhatIsWrongOnce() throws Exception {
        try (var setup = new TriggerSetup()) {
            setup.save(Trigger.Event.ISSUE, "fix", "x", null, null);
            for (int number = 1; number <= 4; number++) {
                setup.issues.put("" + number, TriggerSetup.issue(number, "OWNER", ""));
            }
            setup.look();
            setup.look();
            assertThat(setup.items()).containsExactly("1 STARTED", "2 STARTED", "3 STARTED");
            assertThat(setup.view().problem()).contains("which is the limit");
            assertThat(setup.alertsAbout("which is the limit")).isOne();
            db.sql("update trigger_items set at = now() - interval '2 days'").update();

            // A project that asks for more than was approved does not start, and a person can start it later.
            setup.epiYaml = setup.epiYaml + "requests: { network: [new.test] }\n";
            setup.look();
            assertThat(setup.items()).contains("4 FAILED");
            assertThat(setup.view().problem()).contains("Number 4: ", "need your approval");
            assertThat(setup.alertsAbout("need your approval")).isOne();
            setup.look();
            assertThat(setup.view().problem()).isNull();
            assertThatThrownBy(() -> setup.triggers.start("t", 4L)).isInstanceOf(Approvals.ApprovalNeededException.class);
            assertThatThrownBy(() -> setup.save(Trigger.Event.ISSUE, "fix", "x", null, null))
                    .isInstanceOf(Approvals.ApprovalNeededException.class);
            approvals.approve("https://github.test/you/shop", List.of("reach new.test"));
            setup.triggers.start("t", 4L);
            assertThat(setup.items()).contains("4 STARTED");

            // GitHub says when to come back. That is nothing to wake anybody for, but a wrong token is.
            setup.refuse = 403;
            setup.look();
            assertThat(setup.view().nextAt()).isEqualTo("2100-01-01T00:00:00Z");
            assertThat(setup.view().problem()).contains("no more requests").contains("GIT_TOKEN_GITHUB_TEST");
            assertThat(setup.alertsAbout("no more requests")).isZero();
            setup.refuse = 401;
            setup.look();
            setup.look();
            assertThat(setup.alertsAbout("does not accept the token")).isOne();
            setup.triggers.delete("t");
            assertThat(setup.alertsAbout("trigger t")).isZero();
        } finally {
            approvals.withdraw("https://github.test/you/shop");
        }
    }

    @Test
    void aScheduleStartsOnceAlsoIfItWasMissedAndWaitsForTheRunBefore() throws Exception {
        try (var setup = new TriggerSetup()) {
            setup.save(Trigger.Event.SCHEDULE, "slow", null, "0 0 1 1 *", null);
            assertThat(setup.view().nextAt()).isAfter(java.time.Instant.now());
            setup.triggers.look();
            assertThat(setup.items()).isEmpty();

            setup.gitIsDown = true;
            setup.look();
            assertThat(setup.items()).isEmpty(); // tried again soon, which is no alert
            assertThat(setup.view().nextAt()).isBefore(java.time.Instant.now().plusSeconds(61));
            assertThat(setup.alertsAbout("git is down")).isZero();
            setup.gitIsDown = false;
            setup.look();
            setup.triggers.look();
            assertThat(setup.view().newest()).singleElement().extracting(TriggerStore.Item::state).isEqualTo("STARTED");
            Thread.sleep(1000); // the next time has another second in its name
            setup.look();
            assertThat(setup.view().newest().getFirst().note()).contains("not over");
            assertThat(setup.view().problem()).isNull();

            setup.triggers.pause("t");
            setup.look();
            assertThat(setup.view().newest()).hasSize(2);
            setup.triggers.resume("t");
            assertThat(setup.view().nextAt()).isAfter(java.time.Instant.now());
            setup.triggers.delete("t");
            assertThat(setup.triggers.all()).isEmpty();
        }
    }

    @Test
    void refusesTriggersThatCouldNeverWork() throws Exception {
        try (var setup = new TriggerSetup()) {
            assertThatThrownBy(() -> setup.save(Trigger.Event.ISSUE, "gone", null, null, null)).hasMessageContaining("no workflow 'gone'");
            assertThatThrownBy(() -> setup.save(Trigger.Event.ISSUE, "fix", null, null, null)).hasMessageContaining("Missing inputs");
            assertThatThrownBy(() -> setup.save(Trigger.Event.ISSUE, "fix", "{commit}", null, null)).hasMessageContaining("{commit}, which is not one of");
            assertThatThrownBy(() -> setup.save(Trigger.Event.SCHEDULE, "fix", "{number}", "@daily", null)).hasMessageContaining("does not have");
            assertThatThrownBy(() -> setup.save(Trigger.Event.SCHEDULE, "slow", null, "@daily", "x")).hasMessageContaining("label");
            assertThatThrownBy(() -> setup.save(Trigger.Event.ISSUE, "fix", "x", "@daily", null)).hasMessageContaining("schedule");
            for (String wrong : List.of("", "0 9 * *", "0 0 9 * * *", "61 * * * *", "0 0 30 2 *")) {
                assertThatThrownBy(() -> Triggers.next(wrong, "UTC")).as(wrong).isInstanceOf(BadRequestException.class);
            }
            assertThatThrownBy(() -> Triggers.next("@daily", "Mars/Base")).hasMessageContaining("no time zone");
            var next = Triggers.next("30 9 * * 1-5", "Europe/Madrid").atZone(java.time.ZoneId.of("Europe/Madrid"));
            assertThat(next.toLocalTime()).isEqualTo(java.time.LocalTime.of(9, 30));
            assertThat(next.getDayOfWeek()).isLessThan(java.time.DayOfWeek.SATURDAY);
            assertThat(setup.triggers.all()).isEmpty();
        }
    }
}
