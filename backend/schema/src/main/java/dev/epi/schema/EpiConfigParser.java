package dev.epi.schema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** Reads and checks {@code .epi/epi.yaml}. */
public final class EpiConfigParser {

    public static final String FILE = ".epi/epi.yaml";

    private static final double DEFAULT_CPU = 1;
    private static final long DEFAULT_MEMORY = 2L << 30;
    private static final Duration DEFAULT_MAX_DURATION = Duration.ofHours(1);

    private final YAMLMapper yaml =
            YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private final Schema schema;

    public EpiConfigParser() {
        InputStream source = EpiConfigParser.class.getResourceAsStream("epi-v1.schema.json");
        schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(source);
    }

    public EpiConfig parse(String content) {
        JsonNode root;
        try {
            root = yaml.readTree(content);
        } catch (JacksonException e) {
            throw new InvalidConfigException(FILE, List.of("not valid YAML: " + e.getOriginalMessage()));
        }
        if (root == null || !root.isObject()) {
            throw new InvalidConfigException(FILE, List.of("the file is empty or is not a set of keys and values"));
        }
        List<String> problems = new ArrayList<>();
        for (Error error : schema.validate(root)) {
            problems.add(location(error) + error.getMessage());
        }
        if (problems.isEmpty()) {
            checkWorkflows(root, problems);
        }
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(FILE, problems);
        }
        return convert(root);
    }

    private static String location(Error error) {
        String path = error.getInstanceLocation().toString();
        return path.isEmpty() || path.equals("/") ? "" : path + ": ";
    }

    /** Rules that are clearer in code than in the schema. */
    private static void checkWorkflows(JsonNode root, List<String> problems) {
        root.path("workflows").forEachEntry((name, workflow) -> {
            int number = 0;
            for (JsonNode step : workflow.path("steps")) {
                String where = "/workflows/" + name + "/steps/" + number++ + ": ";
                if (Stream.of("run", "agent", "wait").filter(step::has).count() != 1) {
                    problems.add(where + "a step needs exactly one of 'run', 'agent' and 'wait'");
                }
                if (step.has("agent")) {
                    if (!root.path("requests").path("ai").asBoolean(false)) {
                        problems.add(where + "an 'agent' step needs 'ai: true' in 'requests'");
                    }
                    checkPath(where, step.path("agent").path("spec").asString(), problems);
                }
            }
            for (JsonNode file : workflow.path("keep").path("files")) {
                checkPath("/workflows/" + name + "/keep/files: ", file.asString(), problems);
            }
        });
    }

    private static void checkPath(String where, String value, List<String> problems) {
        Path path = Path.of("/", value).normalize();
        boolean leaves = Path.of(value).isAbsolute() || Path.of(value).normalize().startsWith("..");
        if (leaves || path.getNameCount() == 0) {
            problems.add(where + "'" + value + "' must be a path inside the project");
        }
    }

    private static EpiConfig convert(JsonNode root) {
        JsonNode resources = root.path("resources");
        JsonNode hooks = root.path("hooks");
        Map<String, EpiConfig.Workflow> workflows = new LinkedHashMap<>();
        root.path("workflows").forEachEntry((name, node) -> workflows.put(name, workflow(node)));

        List<EpiConfig.Secret> secrets = new ArrayList<>();
        for (JsonNode secret : root.path("requests").path("secrets")) {
            secrets.add(new EpiConfig.Secret(text(secret, "name"), text(secret, "host")));
        }
        return new EpiConfig(
                new EpiConfig.Resources(
                        resources.path("cpu").asDouble(DEFAULT_CPU),
                        resources.has("memory") ? bytes(text(resources, "memory")) : DEFAULT_MEMORY,
                        resources.has("max_duration") ? duration(resources, "max_duration") : DEFAULT_MAX_DURATION),
                new EpiConfig.Hooks(text(hooks, "pre_init"), text(hooks, "pre_configure"), text(hooks, "after_start"),
                        text(hooks, "before_collect"), text(hooks, "pre_destroy")),
                Map.copyOf(workflows),
                new EpiConfig.Requests(
                        root.path("requests").path("ai").asBoolean(false),
                        strings(root.path("requests").path("network")), List.copyOf(secrets)));
    }

    private static EpiConfig.Workflow workflow(JsonNode node) {
        List<EpiConfig.Step> steps = new ArrayList<>();
        for (JsonNode step : node.path("steps")) {
            steps.add(new EpiConfig.Step(text(step, "run"), agent(step.path("agent")), text(step, "wait"),
                    duration(step, "timeout")));
        }
        JsonNode keep = node.path("keep");
        return new EpiConfig.Workflow(
                strings(node.path("inputs")),
                List.copyOf(steps),
                new EpiConfig.Keep(text(keep, "branch"), strings(keep.path("files"))));
    }

    private static EpiConfig.Agent agent(JsonNode node) {
        return node.isMissingNode() ? null : new EpiConfig.Agent(text(node, "spec"),
                EpiConfig.Program.valueOf(node.path("program").asString("claude").toUpperCase(Locale.ROOT)), text(node, "model"));
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) ? node.path(field).asString() : null;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return List.copyOf(values);
    }

    private static long bytes(String value) {
        long number = Long.parseLong(value.substring(0, value.length() - 2));
        return value.endsWith("gb") ? number << 30 : number << 20;
    }

    private static Duration duration(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        long number = Long.parseLong(value.substring(0, value.length() - 1));
        return switch (value.charAt(value.length() - 1)) {
            case 's' -> Duration.ofSeconds(number);
            case 'm' -> Duration.ofMinutes(number);
            default -> Duration.ofHours(number);
        };
    }
}
