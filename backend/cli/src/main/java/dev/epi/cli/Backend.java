package dev.epi.cli;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The Epi backend's API. */
final class Backend {

    private static final JsonMapper JSON = new JsonMapper();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String url;
    private final String token;

    private Backend(String url, String token) {
        this.url = url;
        this.token = token;
    }

    static Backend connect() throws IOException {
        Path file = Path.of(environment("EPI_TOKEN_FILE", Path.of(System.getProperty("user.home"), ".epi", "token").toString()));
        if (Files.notExists(file)) {
            throw new IOException("There is no token in " + file + ". Start Epi with bin/epi-server.");
        }
        return new Backend(environment("EPI_URL", "http://127.0.0.1:7600"), Files.readString(file).strip());
    }

    private static String environment(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** The project asks for something that nobody approved yet. */
    static final class ApprovalNeededException extends IOException {

        private final List<String> requests;
        private final List<String> approvedBefore;

        ApprovalNeededException(String message, List<String> requests, List<String> approvedBefore) {
            super(message);
            this.requests = requests;
            this.approvedBefore = approvedBefore;
        }

        List<String> requests() {
            return requests;
        }

        List<String> approvedBefore() {
            return approvedBefore;
        }
    }

    JsonNode start(String project, String source, String workflow, String runner, Map<String, String> inputs, Path archive)
            throws IOException, InterruptedException {
        String boundary = "epi-" + UUID.randomUUID();
        String request = JSON.writeValueAsString(
                Map.of("project", project, "source", source, "workflow", workflow, "runner", runner, "inputs", inputs));
        BodyPublisher body = BodyPublishers.concat(
                BodyPublishers.ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"request\"\r\n"
                        + "Content-Type: application/json\r\n\r\n" + request + "\r\n--" + boundary
                        + "\r\nContent-Disposition: form-data; name=\"archive\"; filename=\"project.tar.gz\"\r\n"
                        + "Content-Type: application/gzip\r\n\r\n"),
                BodyPublishers.ofFile(archive),
                BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        return json(send(request("/v1/runs").header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body)));
    }

    /** @return an address that opens the app and logs in once */
    String loginLink() throws IOException, InterruptedException {
        JsonNode answer = json(send(request("/v1/login-codes").POST(BodyPublishers.noBody())));
        return url + "/#login=" + answer.path("code").asString();
    }

    void approve(String source, List<String> requests) throws IOException, InterruptedException {
        String approval = JSON.writeValueAsString(Map.of("source", source, "requests", requests));
        send(request("/v1/approvals").header("Content-Type", "application/json").PUT(BodyPublishers.ofString(approval)));
    }

    JsonNode audit(UUID run) throws IOException, InterruptedException {
        return json(send(request("/v1/runs/" + run + "/audit")));
    }

    JsonNode list() throws IOException, InterruptedException {
        return json(send(request("/v1/runs")));
    }

    JsonNode get(UUID run) throws IOException, InterruptedException {
        return json(send(request("/v1/runs/" + run)));
    }

    JsonNode logs(UUID run, long after) throws IOException, InterruptedException {
        return json(send(request("/v1/runs/" + run + "/logs?after=" + after)));
    }

    /** @return the archive, or null if the run kept no files */
    byte[] results(UUID run) throws IOException, InterruptedException {
        return optional("/v1/runs/" + run + "/results");
    }

    /** @return the run's changes, or null if it kept none */
    byte[] patch(UUID run) throws IOException, InterruptedException {
        return optional("/v1/runs/" + run + "/patch");
    }

    private byte[] optional(String path) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(request(path).build(), BodyHandlers.ofByteArray());
        return response.statusCode() == 404 ? null : checked(response);
    }

    JsonNode workspaces() throws IOException, InterruptedException {
        return json(send(request("/v1/workspaces")));
    }

    JsonNode workspace(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/workspaces/" + name)));
    }

    void createWorkspace(Map<String, Object> workspace) throws IOException, InterruptedException {
        send(request("/v1/workspaces").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(workspace))));
    }

    void changeWorkspace(String name, Map<String, Object> change) throws IOException, InterruptedException {
        send(request("/v1/workspaces/" + name).header("Content-Type", "application/json")
                .method("PATCH", BodyPublishers.ofString(JSON.writeValueAsString(change))));
    }

    JsonNode tools() throws IOException, InterruptedException {
        return json(send(request("/v1/tools")));
    }

    JsonNode skills() throws IOException, InterruptedException {
        return json(send(request("/v1/skills")));
    }

    JsonNode configurations() throws IOException, InterruptedException {
        return json(send(request("/v1/configurations")));
    }

    void saveConfiguration(String name, Map<String, Object> settings) throws IOException, InterruptedException {
        send(request("/v1/configurations/" + name).header("Content-Type", "application/json")
                .PUT(BodyPublishers.ofString(JSON.writeValueAsString(settings))));
    }

    void deleteConfiguration(String name) throws IOException, InterruptedException {
        send(request("/v1/configurations/" + name).DELETE());
    }

    /** Reads the files of a repository, and says what is wrong with them. */
    JsonNode check(Map<String, Object> settings) throws IOException, InterruptedException {
        return json(send(request("/v1/configurations/check").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(settings)))));
    }

    /** @return the run that makes a new prebuilt project folder */
    JsonNode prebuild(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/configurations/" + name + "/prebuild").POST(BodyPublishers.noBody())));
    }

    /** @return the run that makes the machine */
    JsonNode tryOut(Map<String, Object> settings) throws IOException, InterruptedException {
        return json(send(request("/v1/configurations/try").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(settings)))));
    }

    JsonNode health() throws IOException, InterruptedException {
        return json(send(request("/v1/health")));
    }

    JsonNode budgets() throws IOException, InterruptedException {
        return json(send(request("/v1/budgets")));
    }

    JsonNode alerts() throws IOException, InterruptedException {
        return json(send(request("/v1/alerts")));
    }

    void putBudget(String workspace, java.math.BigDecimal dollars, boolean stops) throws IOException, InterruptedException {
        var budget = JSON.createObjectNode().put("workspace", workspace).put("dollars", dollars).put("stops", stops);
        send(request("/v1/budgets").header("Content-Type", "application/json").PUT(BodyPublishers.ofString(budget.toString())));
    }

    void deleteBudget(String workspace) throws IOException, InterruptedException {
        send(request("/v1/budgets" + (workspace == null ? "" : "?workspace=" + workspace)).DELETE());
    }

    void testAlert() throws IOException, InterruptedException {
        send(request("/v1/alerts/test").POST(BodyPublishers.noBody()));
    }

    JsonNode skillSources() throws IOException, InterruptedException {
        return json(send(request("/v1/skill-sources")));
    }

    JsonNode putSkillSource(String name, String gitUrl, String branch) throws IOException, InterruptedException {
        return json(send(request("/v1/skill-sources/" + name).header("Content-Type", "application/json")
                .PUT(BodyPublishers.ofString(JSON.writeValueAsString(Map.of("url", gitUrl, "branch", branch))))));
    }

    JsonNode lookAtSkillSource(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/skill-sources/" + name + "/look").POST(BodyPublishers.noBody())));
    }

    JsonNode skillNews(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/skill-sources/" + name + "/news")));
    }

    /** @param commit whose changes the person has read; empty for the newest */
    JsonNode updateSkillSource(String name, String commit) throws IOException, InterruptedException {
        return json(send(request("/v1/skill-sources/" + name + "/update").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(commit.isEmpty() ? Map.of() : Map.of("commit", commit))))));
    }

    void deleteSkillSource(String name) throws IOException, InterruptedException {
        send(request("/v1/skill-sources/" + name).DELETE());
    }

    JsonNode models() throws IOException, InterruptedException {
        return json(send(request("/v1/models")));
    }

    void putModel(String name, String modelUrl, String model, int context) throws IOException, InterruptedException {
        send(request("/v1/models/" + name).header("Content-Type", "application/json").PUT(BodyPublishers.ofString(
                JSON.writeValueAsString(Map.of("url", modelUrl, "model", model, "context", context)))));
    }

    void deleteModel(String name) throws IOException, InterruptedException {
        send(request("/v1/models/" + name).DELETE());
    }

    JsonNode testModel(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/models/" + name + "/test").POST(BodyPublishers.noBody())));
    }

    JsonNode triggers() throws IOException, InterruptedException {
        return json(send(request("/v1/triggers")));
    }

    void saveTrigger(String name, Map<String, Object> settings) throws IOException, InterruptedException {
        send(request("/v1/triggers/" + name).header("Content-Type", "application/json")
                .PUT(BodyPublishers.ofString(JSON.writeValueAsString(settings))));
    }

    /**
     * @param number of an issue or a pull request, or null
     * @return the run
     */
    JsonNode startTrigger(String name, Long number) throws IOException, InterruptedException {
        return json(send(request("/v1/triggers/" + name + "/start").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.createObjectNode().put("number", number).toString()))));
    }

    /** @param action pause or resume */
    void changeTrigger(String name, String action) throws IOException, InterruptedException {
        send(request("/v1/triggers/" + name + "/" + action).POST(BodyPublishers.noBody()));
    }

    void deleteTrigger(String name) throws IOException, InterruptedException {
        send(request("/v1/triggers/" + name).DELETE());
    }

    JsonNode startWorkspace(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/workspaces/" + name + "/start").POST(BodyPublishers.noBody())));
    }

    void stopWorkspace(String name) throws IOException, InterruptedException {
        send(request("/v1/workspaces/" + name + "/stop").POST(BodyPublishers.noBody()));
    }

    void deleteWorkspace(String name) throws IOException, InterruptedException {
        send(request("/v1/workspaces/" + name).DELETE());
    }

    /** @return the ports on which something listens in a running workspace */
    List<Integer> ports(String name) throws IOException, InterruptedException {
        return json(send(request("/v1/workspaces/" + name + "/ports"))).valueStream().map(JsonNode::asInt).toList();
    }

    /** @return an address that opens the web app on a port of a running workspace, once */
    String previewLink(String name, int port) throws IOException, InterruptedException {
        return json(send(request("/v1/workspaces/" + name + "/previews").header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(Map.of("port", port)))))).path("url").asString();
    }

    JsonNode secrets(String workspace) throws IOException, InterruptedException {
        return json(send(request("/v1/secrets" + (workspace == null ? "" : "?workspace=" + workspace))));
    }

    void putSecret(String workspace, String name, String value) throws IOException, InterruptedException {
        var secret = new java.util.HashMap<String, String>();
        secret.put("workspace", workspace);
        secret.put("name", name);
        secret.put("value", value);
        send(request("/v1/secrets").header("Content-Type", "application/json")
                .PUT(BodyPublishers.ofString(JSON.writeValueAsString(secret))));
    }

    void deleteSecret(String workspace, String name) throws IOException, InterruptedException {
        String query = "?name=" + java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                + (workspace == null ? "" : "&workspace=" + workspace);
        send(request("/v1/secrets" + query).DELETE());
    }

    /** Opens the WebSocket that leads to the SSH server of a running workspace. */
    WebSocket ssh(String name, WebSocket.Listener listener) throws IOException, InterruptedException {
        URI address = URI.create(url.replaceFirst("^http", "ws") + "/v1/workspaces/" + name + "/connect?ssh");
        try {
            return http.newWebSocketBuilder()
                    .header("Authorization", "Bearer " + token)
                    .subprotocols("epi")
                    .buildAsync(address, listener)
                    .get();
        } catch (ExecutionException e) {
            throw new IOException("Could not connect to " + name + ": " + e.getCause().getMessage(), e);
        }
    }

    void cancel(UUID run) throws IOException, InterruptedException {
        send(request("/v1/runs/" + run + "/cancel").POST(BodyPublishers.noBody()));
    }

    void pause(UUID run) throws IOException, InterruptedException {
        send(request("/v1/runs/" + run + "/pause").POST(BodyPublishers.noBody()));
    }

    void resume(UUID run) throws IOException, InterruptedException {
        send(request("/v1/runs/" + run + "/resume").POST(BodyPublishers.noBody()));
    }

    void cancelQuietly(UUID run) {
        try {
            cancel(run);
        } catch (IOException e) {
            System.err.println("Could not stop the run: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(url + path)).header("Authorization", "Bearer " + token);
    }

    private byte[] send(HttpRequest.Builder request) throws IOException, InterruptedException {
        try {
            return checked(http.send(request.build(), BodyHandlers.ofByteArray()));
        } catch (ConnectException e) {
            throw new IOException("No backend at " + url + ". Start it with bin/epi-server.", e);
        }
    }

    private static byte[] checked(HttpResponse<byte[]> response) throws IOException {
        if (response.statusCode() < 300) {
            return response.body();
        }
        if (response.statusCode() == 409) {
            JsonNode problem = json(response.body());
            List<String> requests = new ArrayList<>();
            problem.path("requests").forEach(line -> requests.add(line.asString()));
            List<String> before = new ArrayList<>();
            problem.path("approvedBefore").forEach(line -> before.add(line.asString()));
            throw new ApprovalNeededException(detailOf(response.body()), requests, before);
        }
        String detail = switch (response.statusCode()) {
            case 401 -> "The backend does not accept this token";
            case 404 -> "There is no such run";
            default -> detailOf(response.body());
        };
        throw new IOException(detail == null ? "The backend answered with status " + response.statusCode() : detail);
    }

    private static String detailOf(byte[] body) {
        try {
            return JSON.readTree(body).path("detail").asString(null);
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    private static JsonNode json(byte[] body) throws IOException {
        try (InputStream in = new ByteArrayInputStream(body)) {
            return JSON.readTree(in);
        }
    }
}
