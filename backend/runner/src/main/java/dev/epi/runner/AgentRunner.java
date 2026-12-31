package dev.epi.runner;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Moves files and runs commands through the Epi agent in the container, so that
 * this works the same everywhere. A subclass only says how to reach the agent.
 */
public abstract class AgentRunner implements Runner {

    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);
    /** Extra time for the agent to end a command that timed out and to report it. */
    private static final Duration EXEC_MARGIN = Duration.ofSeconds(30);

    /** Project code can interfere with the agent, so what it says has limits. */
    private static final int MOST_PORTS = 50;
    private static final long LARGEST_NUMBER = 1L << 50;
    private static final int LARGEST_EDIT = 16 << 20;

    private final JsonMapper json = new JsonMapper();

    /**
     * Sends one request to the agent and copies the answer to {@code answer} as it arrives.
     *
     * @throws RunnerException if the agent can't be reached, refuses, or takes longer than {@code timeout}
     */
    protected abstract void call(
            String containerId, AgentRequest request, OutputStream answer, Duration timeout);

    public record AgentRequest(String method, String path, InputStream body, long bodyLength) {}

    @Override
    public void upload(String containerId, Path archive) {
        try (InputStream body = Files.newInputStream(archive)) {
            var request = new AgentRequest("PUT", "/v1/files", body, Files.size(archive));
            call(containerId, request, OutputStream.nullOutputStream(), TRANSFER_TIMEOUT);
        } catch (IOException e) {
            throw new RunnerException("Could not read the project archive", e);
        }
    }

    @Override
    public ExecResult exec(String containerId, Command command, OutputListener output) {
        var answer = new ExecAnswer(json, output);
        call(containerId, json("POST", "/v1/exec", execRequest(command)), answer, command.timeout().plus(EXEC_MARGIN));
        return answer.result();
    }

    @Override
    public Duration idleTerminals(String containerId) {
        var answer = new java.io.ByteArrayOutputStream();
        call(containerId, new AgentRequest("GET", "/v1/activity", InputStream.nullInputStream(), 0),
                new LimitedOutputStream(answer, 1 << 16), Duration.ofSeconds(20));
        // Project code can interfere with the agent, so this is only a hint.
        return Duration.ofSeconds(Math.max(0, json.readTree(answer.toByteArray()).path("idle_seconds").asLong()));
    }

    @Override
    public List<Integer> ports(String containerId) {
        var answer = new java.io.ByteArrayOutputStream();
        call(containerId, new AgentRequest("GET", "/v1/ports", InputStream.nullInputStream(), 0),
                new LimitedOutputStream(answer, 1 << 16), Duration.ofSeconds(20));
        return json.readTree(answer.toByteArray()).path("ports").valueStream()
                .map(port -> port.asInt(0)).filter(port -> port > 0 && port <= 65535).limit(MOST_PORTS).toList();
    }

    @Override
    public Consumption consumption(String containerId) {
        var answer = new java.io.ByteArrayOutputStream();
        call(containerId, new AgentRequest("GET", "/v1/usage", InputStream.nullInputStream(), 0),
                new LimitedOutputStream(answer, 1 << 16), Duration.ofSeconds(20));
        var said = json.readTree(answer.toByteArray());
        java.util.function.ToLongFunction<String> number =
                name -> Math.clamp(said.path(name).asLong(0), 0, LARGEST_NUMBER);
        return new Consumption(number.applyAsLong("cpu_millis"), number.applyAsLong("memory_bytes"),
                number.applyAsLong("memory_limit_bytes"), number.applyAsLong("out_of_memory"),
                number.applyAsLong("disk_bytes"), number.applyAsLong("disk_total_bytes"));
    }

    @Override
    public byte[] edit(String containerId, String action, byte[] request) {
        var answer = new java.io.ByteArrayOutputStream();
        call(containerId, new AgentRequest("POST", "/v1/editor/" + action, new ByteArrayInputStream(request), request.length),
                new LimitedOutputStream(answer, LARGEST_EDIT), Duration.ofSeconds(30));
        return answer.toByteArray();
    }

    protected final ExecAnswer newExecAnswer(OutputListener output) {
        return new ExecAnswer(json, output);
    }

    protected static Map<String, Object> execRequest(Command command) {
        return Map.of("command", command.arguments(), "env", command.environment(),
                "timeout_seconds", Math.max(1, command.timeout().toSeconds()));
    }

    @Override
    public void download(String containerId, List<String> paths, long maxBytes, Path target) {
        collect(containerId, paths, false, maxBytes, target);
    }

    @Override
    public void saveWorkspace(String containerId, long maxBytes, Path target) {
        collect(containerId, List.of("."), true, maxBytes, target);
    }

    private void collect(String containerId, List<String> paths, boolean links, long maxBytes, Path target) {
        // Compression can add a little, so allow some more than the files themselves.
        long limit = maxBytes + (maxBytes >> 4) + (1 << 20);
        try (OutputStream file = new LimitedOutputStream(Files.newOutputStream(target), limit)) {
            call(containerId, json("POST", "/v1/collect", Map.of("paths", paths, "links", links, "max_bytes", maxBytes)),
                    file, TRANSFER_TIMEOUT);
        } catch (IOException e) {
            throw new RunnerException("Could not store the results", e);
        }
    }

    protected final AgentRequest json(String method, String path, Object body) {
        byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        return new AgentRequest(method, path, new ByteArrayInputStream(bytes), bytes.length);
    }
}
