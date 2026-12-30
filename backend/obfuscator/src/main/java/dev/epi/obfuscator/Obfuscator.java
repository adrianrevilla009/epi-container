package dev.epi.obfuscator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Stands between Traefik and the AI provider. It replaces secrets and personal data in requests, and
 * puts them back in the answers. A request that it can't read is refused, never passed on as it is.
 */
public final class Obfuscator {

    /** Set by the backend's answer to Traefik. Values get different placeholders in each run. */
    private static final String RUN = "X-Epi-Run";
    private static final String API_KEY = "x-api-key";
    private static final int MAX_REQUEST = 64 << 20;
    private static final Set<String> NOT_PASSED_ON = Set.of("host", "connection", "content-length", "transfer-encoding",
            "expect", "upgrade", "accept-encoding", "x-epi-run", "x-real-ip", "te", "trailer", "keep-alive");
    private static final Set<String> NOT_PASSED_BACK = Set.of("connection", "content-length", "transfer-encoding", "keep-alive");

    private final String provider;
    private final URI report;
    private final Path secretsFile;
    private final String secretsVariable;
    private final byte[] key = new byte[32];
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    /**
     * @param report where to tell the backend what was hidden, or null
     * @param secretsFile {@code NAME=value} lines; need not exist
     * @param secretsVariable the same lines, instead of a file; or null
     */
    /** Whether a request that looks like a prompt injection is refused, instead of only reported. */
    boolean blocking;

    Obfuscator(String provider, URI report, Path secretsFile, String secretsVariable) {
        this.provider = provider;
        this.report = report;
        this.secretsFile = secretsFile;
        this.secretsVariable = secretsVariable;
        new SecureRandom().nextBytes(key);
    }

    public static void main(String[] args) throws IOException {
        var obfuscator = new Obfuscator(System.getenv("EPI_AI_URL"), URI.create(System.getenv("EPI_REPORT_URL")),
                Path.of(System.getenv().getOrDefault("EPI_SECRETS_FILE", "/none")), System.getenv("EPI_SECRETS"));
        obfuscator.blocking = "block".equals(System.getenv("EPI_GUARD"));
        obfuscator.start(new InetSocketAddress(System.getenv().getOrDefault("EPI_LISTEN_ADDRESS", "0.0.0.0"), 7800));
    }

    HttpServer start(InetSocketAddress address) throws IOException {
        HttpServer server = HttpServer.create(address, 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            var measured = new Measured();
            String run = exchange.getRequestHeaders().getFirst(RUN);
            try {
                if (run == null) {
                    refuse(exchange, 403, "this request did not come through the gateway");
                    return;
                }
                handle(exchange, run, measured);
            } catch (CallerGone e) {
                measured.failed(Measured.By.CALLER, "stopped");
            } catch (IOException | RuntimeException e) {
                // Without the message, which could repeat a part of the request.
                System.err.println("An AI request failed: " + e.getClass().getName());
                measured.failed(measured.isSent() ? Measured.By.PROVIDER : Measured.By.EPI,
                        measured.isSent() ? "broken_answer" : "internal");
                if (exchange.getResponseCode() == -1) {
                    refuse(exchange, 502, "the AI request failed");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close(); // only now, or the refusal would never arrive
                if (run != null) {
                    tell("requests", measured.report(run, exchange.getRequestURI().toString()));
                }
            }
        });
        server.start();
        return server;
    }

    /** The program in the container closed the connection, for example because a person pressed Escape. */
    private static final class CallerGone extends IOException {
        private CallerGone(IOException cause) {
            super(cause);
        }
    }

    /** An answer's way back. What fails here is not the provider's fault. */
    private static final class ToCaller extends java.io.FilterOutputStream {

        private ToCaller(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] bytes, int from, int length) throws IOException {
            try {
                out.write(bytes, from, length);
            } catch (IOException e) {
                throw new CallerGone(e);
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException e) {
                throw new CallerGone(e);
            }
        }
    }

    private void handle(HttpExchange exchange, String run, Measured measured) throws IOException, InterruptedException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) {
            measured.failed(Measured.By.EPI, "too_large");
            refuse(exchange, 413, "the AI request is too large");
            return;
        }
        var placeholders = new Placeholders(new Detector(knownSecrets(run)), key, run);
        var messages = new Messages(placeholders);
        String model = "unknown";
        Route route;
        if (body.length > 0) {
            try {
                ObjectNode request = (ObjectNode) Messages.JSON.readTree(body);
                model = request.path("model").asString(model);
                measured.model = model;
                Map<String, Integer> signs = blocking ? Guard.signsAnywhere(request) : Guard.signs(request);
                measured.signs = signs.size();
                if (!signs.isEmpty()) {
                    tell("warnings", Map.of("run", run, "signs", signs, "blocked", blocking));
                    if (blocking) {
                        measured.failed(Measured.By.EPI, "prompt_injection");
                        refuse(exchange, 400, "Epi blocked this AI request, because it looks like a prompt injection: "
                                + String.join(", ", signs.keySet()) + ". Start a new conversation to go on.");
                        return;
                    }
                }
                route = route(run, model);
                if (route.model() != null) {
                    request.put("model", route.model());
                }
                messages.hide(request);
                body = Messages.JSON.writeValueAsBytes(request);
            } catch (JacksonException | ClassCastException e) {
                measured.failed(Measured.By.EPI, "unreadable");
                refuse(exchange, 400, "the AI request is not a JSON object");
                return;
            }
            measured.hidden = placeholders.counts();
            report(run, placeholders);
        } else {
            route = route(run, model);
        }
        if (route.name() != null) {
            measured.model = route.name();
            measured.own = true;
        }
        if (route.refused() != null) {
            measured.failed(Measured.By.EPI, "not_allowed");
            refuse(exchange, 403, route.refused());
            return;
        }
        if (route.url() == null && report != null && !exchange.getRequestHeaders().containsKey(API_KEY)) {
            measured.failed(Measured.By.EPI, "no_key");
            refuse(exchange, 403, "there is no ANTHROPIC_API_KEY. Add it as a secret, or use one of your own models");
            return;
        }
        HttpResponse<InputStream> answer;
        measured.sent();
        try {
            answer = http.send(forward(exchange, body, route), BodyHandlers.ofInputStream());
        } catch (ConnectException e) {
            measured.failed(Measured.By.PROVIDER, "unreachable");
            refuse(exchange, 502, route.name() == null ? "the AI provider can't be reached"
                    : "your model " + route.name() + " can't be reached. Is its server running?");
            return;
        }
        measured.answered(answer.statusCode());
        answer.headers().map().forEach((name, values) -> {
            if (!name.startsWith(":") && !NOT_PASSED_BACK.contains(name.toLowerCase())) {
                exchange.getResponseHeaders().put(name, values);
            }
        });
        var usage = new Usage(model, route.name());
        measured.usage = usage;
        try (InputStream from = answer.body()) {
            if (answer.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                begin(exchange, answer.statusCode(), 0);
                restoreStream(from, new ToCaller(exchange.getResponseBody()), messages, usage, measured);
            } else {
                byte[] restored = restore(from.readAllBytes(), messages, usage, measured);
                begin(exchange, answer.statusCode(), restored.length == 0 ? -1 : restored.length);
                new ToCaller(exchange.getResponseBody()).write(restored);
            }
        } finally {
            // Also when the caller went away: the provider counts what it sent.
            Map<String, Object> used = usage.report(run);
            if (!used.isEmpty()) {
                tell("usage", used);
            }
        }
    }

    private static void begin(HttpExchange exchange, int status, long length) throws CallerGone {
        try {
            exchange.sendResponseHeaders(status, length);
        } catch (IOException e) {
            throw new CallerGone(e);
        }
    }

    private HttpRequest forward(HttpExchange exchange, byte[] body, Route route) {
        boolean own = route.url() != null;
        var request = HttpRequest.newBuilder(URI.create((own ? route.url() : provider) + exchange.getRequestURI()))
                .method(exchange.getRequestMethod(), body.length == 0 ? BodyPublishers.noBody() : BodyPublishers.ofByteArray(body));
        exchange.getRequestHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase();
            // The provider's key is for the provider only.
            if (own && lower.equals(API_KEY)) {
                return;
            }
            if (!NOT_PASSED_ON.contains(lower) && !lower.startsWith("x-forwarded-")) {
                values.forEach(value -> request.header(name, value));
            }
        });
        return request.build();
    }

    private static byte[] restore(byte[] answer, Messages messages, Usage usage, Measured measured) {
        try {
            JsonNode json = Messages.JSON.readTree(answer);
            if (json == null || json.isMissingNode()) {
                return answer;
            }
            measured.read(json);
            usage.read(json);
            return Messages.JSON.writeValueAsBytes(messages.restore(json));
        } catch (JacksonException notJson) {
            return answer; // it can only contain placeholders
        }
    }

    /** Server-sent events. The API puts the data of each event on one line. */
    static void restoreStream(InputStream from, OutputStream to, Messages messages, Usage usage, Measured measured) throws IOException {
        var lines = new BufferedReader(new InputStreamReader(from, StandardCharsets.UTF_8));
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            if (line.startsWith("event:")) {
                continue; // written below, because the number of events can change
            }
            if (!line.startsWith("data:")) {
                if (!line.isEmpty()) {
                    to.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
                }
                continue;
            }
            JsonNode event = Messages.JSON.readTree(line.substring("data:".length()));
            measured.read(event);
            usage.read(event);
            for (JsonNode restored : messages.restoreEvent(event)) {
                String text = "event: " + restored.path("type").asString("message") + "\ndata: "
                        + Messages.JSON.writeValueAsString(restored) + "\n\n";
                to.write(text.getBytes(StandardCharsets.UTF_8));
            }
            to.flush();
        }
    }

    /** Read for each request, so that a changed file counts at once. */
    private List<String> knownSecrets(String run) throws IOException, InterruptedException {
        List<String> lines = secretsVariable != null ? secretsVariable.lines().toList()
                : Files.exists(secretsFile) ? Files.readAllLines(secretsFile) : List.of();
        var values = new ArrayList<>(lines.stream()
                .filter(line -> !line.startsWith("#") && line.contains("="))
                .map(line -> line.substring(line.indexOf('=') + 1).strip())
                .toList());
        values.addAll(vaultValues(run));
        return values;
    }

    /**
     * Where a request goes. Names as in the backend's answer.
     *
     * @param url one of the person's own models, or null for the AI provider
     * @param model what it is called there, or null for no change
     * @param name how the person calls it, or null for the AI provider
     * @param refused why it must not go out, or null
     */
    private record Route(String url, String model, String name, String refused) {}

    /** Without the backend's answer nothing is sent, because it could go to the wrong place. */
    private Route route(String run, String model) throws IOException, InterruptedException {
        if (report == null) {
            return new Route(null, null, null, null);
        }
        var request = HttpRequest.newBuilder(report.resolve("route?run=" + URLEncoder.encode(run, StandardCharsets.UTF_8)
                + "&model=" + URLEncoder.encode(model, StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(10)).build();
        var answer = http.send(request, BodyHandlers.ofString());
        if (answer.statusCode() != 200) {
            throw new IOException("The backend did not say where the request goes");
        }
        try {
            return Messages.JSON.readValue(answer.body(), Route.class);
        } catch (JacksonException e) {
            throw new IOException("The backend's answer can't be read", e);
        }
    }

    /** Those in the backend's vault. Without them nothing is sent, because they could then slip through. */
    private List<String> vaultValues(String run) throws IOException, InterruptedException {
        if (report == null) {
            return List.of();
        }
        var request = HttpRequest.newBuilder(report.resolve("secrets?run=" + URLEncoder.encode(run, StandardCharsets.UTF_8)))
                .timeout(Duration.ofSeconds(10)).build();
        var answer = http.send(request, BodyHandlers.ofString());
        if (answer.statusCode() != 200) {
            throw new IOException("The backend did not say which values are secret");
        }
        return Messages.JSON.readTree(answer.body()).valueStream().map(JsonNode::asString).toList();
    }

    /** Tells the backend's audit log how many values were hidden, but not which. */
    private void report(String run, Placeholders placeholders) {
        if (!placeholders.counts().isEmpty()) {
            tell("hidden", Map.of("run", run, "hidden", placeholders.counts()));
        }
    }

    /** @param what the last part of the backend's address for it */
    private void tell(String what, Map<String, ?> message) {
        if (report == null) {
            return;
        }
        var request = HttpRequest.newBuilder(report.resolve(what)).header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(Messages.JSON.writeValueAsString(message))).build();
        http.sendAsync(request, BodyHandlers.discarding());
    }

    private static void refuse(HttpExchange exchange, int status, String reason) throws IOException {
        byte[] body = Messages.JSON.writeValueAsBytes(Map.of("type", "error",
                "error", Map.of("type", "invalid_request_error", "message", "Epi: " + reason)));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
