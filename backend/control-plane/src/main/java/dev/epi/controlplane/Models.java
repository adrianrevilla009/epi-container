package dev.epi.controlplane;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The models that a person runs themselves, and which way each AI request goes. Such a model must understand
 * Anthropic's Messages API, as Ollama does, so that everything on the way there works as it does for Claude.
 */
@Component
class Models {

    static final String CLAUDE = "claude-";

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,39}");
    private static final Pattern CLAUDE_NAME = Pattern.compile("claude-[a-z0-9.-]{1,60}");
    private static final Set<String> THIS_COMPUTER = Set.of("localhost", "127.0.0.1", "[::1]");
    /** A large model can take minutes to load. */
    private static final Duration PATIENCE = Duration.ofMinutes(5);

    /**
     * @param url where its server is, without the path of the API
     * @param model what the server calls it
     * @param context how many tokens it can take in at once
     */
    record Model(String name, String url, String model, int context) {}

    /**
     * Where one AI request goes.
     *
     * @param url null for the AI provider
     * @param model what to ask for there; null to leave it as it is
     * @param name the registered name; null for the AI provider
     * @param refused why the request must not go out; null if it may
     */
    record Route(String url, String model, String name, String refused) {

        static final Route PROVIDER = new Route(null, null, null, null);

        static Route refuse(String reason) {
            return new Route(null, null, null, reason);
        }
    }

    private final JdbcClient db;
    private final Budgets budgets;
    private final String hostAddress;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = new JsonMapper();

    Models(JdbcClient db, Budgets budgets, EpiProperties properties) {
        this.db = db;
        this.budgets = budgets;
        this.hostAddress = properties.gateway().hostAddress();
    }

    List<Model> all() {
        return db.sql("select * from models order by name").query(Model.class).list();
    }

    Optional<Model> find(String name) {
        return db.sql("select * from models where name = ?").param(name).query(Model.class).optional();
    }

    /** Adds or replaces it. */
    void put(Model model) {
        if (model.name() == null || !NAME.matcher(model.name()).matches() || model.name().startsWith(CLAUDE)) {
            throw new BadRequestException("A model's name has up to 40 small letters, digits, '.', '_' and '-', and does not"
                    + " start with '" + CLAUDE + "'");
        }
        if (model.model() == null || model.model().isBlank() || model.model().length() > 200) {
            throw new BadRequestException("Say what the server calls the model, as in the output of 'ollama list'");
        }
        if (model.context() < 1_000 || model.context() > 10_000_000) {
            throw new BadRequestException("The context is between 1000 and 10000000 tokens");
        }
        String url = checked(model.url());
        reachable(url);
        db.sql("""
                insert into models (name, url, model, context) values (?, ?, ?, ?)
                on conflict (name) do update set url = excluded.url, model = excluded.model, context = excluded.context
                """)
                .params(model.name(), url, model.model().strip(), model.context()).update();
    }

    void delete(String name) {
        if (db.sql("delete from models where name = ?").param(name).update() == 0) {
            throw unknown(name);
        }
    }

    /** @param name empty for the default of the AI programs, one of Claude's, or a registered one */
    String checkedChoice(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        String choice = name.strip();
        if (!CLAUDE_NAME.matcher(choice).matches() && find(choice).isEmpty()) {
            throw unknown(choice);
        }
        return choice;
    }

    boolean isOwn(String choice) {
        return !choice.isEmpty() && !choice.startsWith(CLAUDE);
    }

    private BadRequestException unknown(String name) {
        List<String> names = all().stream().map(Model::name).toList();
        return new BadRequestException("There is no model '" + name + "'. "
                + (names.isEmpty() ? "Add it on the page Models" : "Yours are: " + String.join(", ", names)));
    }

    /** Decides for each AI request. The run's token was checked already. */
    Route route(UUID run, String requested) {
        Optional<Model> own = find(requested);
        if (own.isPresent()) {
            return new Route(reachable(own.get().url()), own.get().model(), own.get().name(), null);
        }
        record Rules(UUID workspaceId, boolean localOnly) {}
        Rules rules = db.sql("select workspace_id, local_only from runs join run_grants on run_id = id where id = ?")
                .param(run).query(Rules.class).optional().orElse(null);
        if (rules == null) {
            return Route.refuse("this run is over");
        }
        if (rules.localOnly()) {
            return Route.refuse("this machine uses only your own models, and '" + requested + "' is not one of them");
        }
        return budgets.whatIsUsedUp(rules.workspaceId()).map(Route::refuse).orElse(Route.PROVIDER);
    }

    record Answer(String text, long milliseconds) {}

    /** Asks it something small, which also loads it. */
    Answer test(String name) {
        Model model = find(name).orElseThrow(() -> unknown(name));
        String question = json.writeValueAsString(Map.of("model", model.model(), "max_tokens", 200,
                "thinking", Map.of("type", "disabled"),
                "messages", List.of(Map.of("role", "user", "content", "Answer with one word: ready"))));
        long start = System.nanoTime();
        try {
            var request = HttpRequest.newBuilder(URI.create(reachable(model.url()) + "/v1/messages")).timeout(PATIENCE)
                    .header("Content-Type", "application/json").header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(question)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = json.readTree(response.body());
            if (response.statusCode() != 200) {
                String reason = body.path("error").path("message").asString("");
                throw new BadRequestException(model.url() + " answered with status " + response.statusCode()
                        + (reason.isEmpty() ? "" : ": " + (reason.length() > 300 ? reason.substring(0, 300) : reason)));
            }
            String text = body.path("content").valueStream().map(part -> part.path("text").asString("")).reduce("", String::concat);
            // A model that thinks first may not get further than that in so few tokens.
            return new Answer(text.isBlank() ? "(only thoughts so far, which is fine)" : text.strip(),
                    Duration.ofNanos(System.nanoTime() - start).toMillis());
        } catch (JacksonException e) {
            throw new BadRequestException(model.url() + " answered, but not like Anthropic's Messages API. Ollama needs version"
                    + " 0.14 or newer");
        } catch (IOException e) {
            throw new BadRequestException(model.url() + " does not answer. Is the server running, and does it accept"
                    + " connections from containers? The guide says how, under 'Your own models'");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BadRequestException("Epi is stopping");
        }
    }

    private static String checked(String text) {
        try {
            URI url = new URI(text == null ? "" : text.strip().replaceFirst("/+$", "").replaceFirst("/v1$", ""));
            if (Set.of("http", "https").contains(String.valueOf(url.getScheme())) && url.getHost() != null
                    && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null) {
                return url.toString();
            }
        } catch (URISyntaxException e) {
            // said below
        }
        throw new BadRequestException("The address must be like http://localhost:11434");
    }

    /** Epi's programs are in containers of their own, where "localhost" would be themselves. */
    private String reachable(String url) {
        URI address = URI.create(url);
        if (!THIS_COMPUTER.contains(address.getHost())) {
            return url;
        }
        if (hostAddress == null || hostAddress.isBlank()) {
            throw new BadRequestException("This Epi does not run on your computer, so it can't reach a model on " + address.getHost());
        }
        return url.replaceFirst(Pattern.quote(address.getHost()), hostAddress);
    }
}
