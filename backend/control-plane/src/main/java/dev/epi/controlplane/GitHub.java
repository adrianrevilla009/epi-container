package dev.epi.controlplane;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads issues and pull requests from GitHub, or from a company's own GitHub Enterprise Server. Epi asks, because
 * GitHub could not reach a computer behind a router to tell it. It never writes there.
 */
@Component
class GitHub {

    private static final Pattern REPOSITORY = Pattern.compile("/([A-Za-z0-9._-]+/[A-Za-z0-9._-]+?)(\\.git)?");
    private static final int PAGE = 100;
    private static final int MAX_PAGES = 10;
    /** What a workflow gets of a long text. All inputs of a run have to fit into one command. */
    private static final int MAX_TEXT = 20_000;
    /** Whom GitHub calls a part of the repository. Everybody else can open an issue in a public one too. */
    private static final Set<String> TRUSTED = Set.of("OWNER", "MEMBER", "COLLABORATOR");

    /**
     * An open issue or pull request.
     *
     * @param trusted whether its author belongs to the repository
     * @param commit null for an issue
     * @param values what the inputs of a workflow can be made of
     */
    record Item(long number, String author, boolean trusted, String commit, Map<String, String> values) {

        /** A new commit makes a pull request something new. An issue stays the same one. */
        String key() {
            return commit == null ? String.valueOf(number) : number + "@" + commit;
        }
    }

    /** @param etag stands for this state of the list, to ask only for changes the next time */
    record Answer(List<Item> items, String etag) {}

    private final Secrets secrets;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final JsonMapper json = new JsonMapper();

    GitHub(Secrets secrets) {
        this.secrets = secrets;
    }

    /** The names in {@link Item#values}. */
    static Set<String> valueNames(Trigger.Event event) {
        return switch (event) {
            case SCHEDULE -> Set.of();
            case ISSUE -> Set.of("number", "title", "body", "author", "url");
            case PULL_REQUEST -> Set.of("number", "title", "body", "author", "url", "branch", "base", "commit");
        };
    }

    boolean hasToken(String url) {
        return token(url).isPresent();
    }

    private Optional<String> token(String url) {
        return secrets.find(GitServer.tokenName(URI.create(url).getHost()), null);
    }

    /**
     * Reads the open ones, those that changed last first, and stops at a page on which all are known.
     *
     * @param branch only pull requests into this one; empty for all
     * @param label only those with it; empty for all
     * @param etag from the last answer, or null. If nothing changed since then, there are no items
     */
    Answer open(Trigger.Event event, String url, String branch, String label, String etag, Predicate<Item> known) {
        String query = "?state=open&sort=updated&direction=desc&per_page=" + PAGE;
        if (event == Trigger.Event.PULL_REQUEST) {
            query += branch.isEmpty() ? "" : "&base=" + encoded(branch);
        } else {
            query += label.isEmpty() ? "" : "&labels=" + encoded(label);
        }
        List<Item> items = new ArrayList<>();
        String newEtag = null;
        for (int page = 1; ; page++) {
            HttpResponse<String> response = get(url, path(event) + query + (page == 1 ? "" : "&page=" + page), page == 1 ? etag : null);
            if (response.statusCode() == 304) {
                return new Answer(List.of(), etag);
            }
            if (page == 1) {
                newEtag = response.headers().firstValue("ETag").orElse(null);
            }
            JsonNode list = parse(response.body());
            List<Item> found = new ArrayList<>();
            for (JsonNode node : list) {
                // GitHub lists pull requests as issues too, and can't filter them by label.
                boolean wanted = event == Trigger.Event.ISSUE ? !node.has("pull_request")
                        : !node.path("draft").asBoolean(false) && (label.isEmpty() || hasLabel(node, label));
                if (wanted) {
                    found.add(item(event, node));
                }
            }
            items.addAll(found);
            if (list.size() < PAGE || (!found.isEmpty() && found.stream().allMatch(known))) {
                return new Answer(items, newEtag);
            }
            if (page == MAX_PAGES) {
                throw new BadRequestException("This repository has more than " + PAGE * MAX_PAGES + " open "
                        + (event == Trigger.Event.ISSUE ? "issues. Choose a label" : "pull requests. Choose the branch they go into"));
            }
        }
    }

    Item one(Trigger.Event event, String url, long number) {
        JsonNode node = parse(get(url, path(event) + "/" + number, null).body());
        if (event == Trigger.Event.ISSUE && node.has("pull_request")) {
            throw new BadRequestException("Number " + number + " is a pull request, not an issue");
        }
        return item(event, node);
    }

    private static String path(Trigger.Event event) {
        return event == Trigger.Event.ISSUE ? "/issues" : "/pulls";
    }

    private static boolean hasLabel(JsonNode node, String label) {
        return node.path("labels").valueStream().anyMatch(each -> each.path("name").asString("").equalsIgnoreCase(label));
    }

    private static Item item(Trigger.Event event, JsonNode node) {
        long number = node.path("number").asLong(0);
        String author = node.path("user").path("login").asString("ghost"); // what GitHub calls a deleted account
        Map<String, String> values = new LinkedHashMap<>();
        values.put("number", String.valueOf(number));
        values.put("title", readable(node.path("title").asString("")));
        values.put("body", readable(node.path("body").asString("")));
        values.put("author", author);
        values.put("url", node.path("html_url").asString(""));
        String commit = null;
        if (event == Trigger.Event.PULL_REQUEST) {
            commit = node.path("head").path("sha").asString("");
            values.put("branch", node.path("head").path("ref").asString(""));
            values.put("base", node.path("base").path("ref").asString(""));
            values.put("commit", commit);
        }
        return new Item(number, author, TRUSTED.contains(node.path("author_association").asString("")), commit, values);
    }

    /** A variable can't hold every character, or a text of any length. */
    private static String readable(String text) {
        String clean = text.replace("\r\n", "\n").replaceAll("[\\p{Cntrl}&&[^\n\t]]", "");
        if (clean.length() <= MAX_TEXT) {
            return clean;
        }
        int end = Character.isHighSurrogate(clean.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT;
        return clean.substring(0, end) + "\n(shortened)";
    }

    private HttpResponse<String> get(String url, String path, String etag) {
        URI address = URI.create(url);
        Matcher repository = REPOSITORY.matcher(address.getRawPath());
        if (!repository.matches()) {
            throw new BadRequestException("The address must look like https://github.com/you/project");
        }
        var request = HttpRequest.newBuilder(URI.create(api(address) + "/repos/" + repository.group(1) + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "epi");
        Optional<String> token = token(url);
        token.ifPresent(value -> request.header("Authorization", "Bearer " + value));
        if (etag != null) {
            request.header("If-None-Match", etag);
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UnreachableException(address.getHost() + " does not answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnreachableException("Epi is stopping");
        }
        int status = response.statusCode();
        if (status == 200 || (status == 304 && etag != null)) {
            return response;
        }
        throw refused(response, address, token.isPresent());
    }

    /** The second is where GitHub Enterprise Server has it. */
    String api(URI repository) {
        return repository.getHost().equals("github.com") ? "https://api.github.com"
                : "https://" + repository.getRawAuthority() + "/api/v3";
    }

    private static BadRequestException refused(HttpResponse<String> response, URI address, boolean withToken) {
        int status = response.statusCode();
        String tokenName = GitServer.tokenName(address.getHost());
        Optional<Instant> retryAt = retryAt(response);
        if ((status == 403 || status == 429) && retryAt.isPresent()) {
            return new UnreachableException(address.getHost() + " wants no more requests for now"
                    + (withToken ? "" : ". With a token in the secret " + tokenName + " it allows many more"), retryAt.get());
        }
        if (status >= 500) {
            return new UnreachableException(address.getHost() + " answered with status " + status);
        }
        return new BadRequestException(switch (status) {
            case 401 -> address.getHost() + " does not accept the token in the secret " + tokenName;
            case 403, 404 -> address.getHost() + " does not show this. Is the address right, and is it on GitHub? "
                    + (withToken ? "The token in the secret " + tokenName + " needs read access to issues and pull requests"
                    : "If the repository is private, save a token as the secret " + tokenName);
            case 301, 302, 307, 308 -> "This repository has moved. Use its new address";
            default -> address.getHost() + " answered with status " + status;
        });
    }

    /** @return when to ask again, if the answer is about too many requests */
    private static Optional<Instant> retryAt(HttpResponse<String> response) {
        var headers = response.headers();
        try {
            if (headers.firstValue("Retry-After").isPresent()) {
                return headers.firstValue("Retry-After").map(seconds -> Instant.now().plusSeconds(Long.parseLong(seconds)));
            }
            if (headers.firstValue("X-RateLimit-Remaining").filter("0"::equals).isPresent()) {
                return headers.firstValue("X-RateLimit-Reset").map(time -> Instant.ofEpochSecond(Long.parseLong(time)));
            }
        } catch (NumberFormatException e) {
            // said below
        }
        return response.statusCode() == 429 ? Optional.of(Instant.now().plus(Duration.ofMinutes(1))) : Optional.empty();
    }

    private JsonNode parse(String body) {
        try {
            return json.readTree(body);
        } catch (JacksonException e) {
            throw new BadRequestException("This server does not answer like GitHub");
        }
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
