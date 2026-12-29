package dev.epi.schema;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The part of {@code devcontainer.json} that Epi uses: the image, variables and setup commands.
 * Settings that would weaken isolation are refused, not ignored, so that nobody
 * believes they are in effect.
 *
 * @param image the image to use, or null if there is a {@code build}
 * @param features what to install on top of the image, in the order in which the file names it
 * @param setup the setup commands, in the order in which they must run
 * @param warnings settings that are accepted but have no effect
 */
public record DevContainer(
        String image, Build build, List<Feature> features, Map<String, String> environment, List<Setup> setup,
        List<String> warnings) {

    /**
     * @param reference where it comes from: an entry of a registry, or {@code ./name} for a folder in
     *        {@code .devcontainer}
     */
    public record Feature(String reference, Map<String, String> options) {}

    /** Both end up in a Dockerfile, where a space or a new line would start something else. */
    private static final Pattern IMAGE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:@-]*");
    private static final Pattern STAGE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /**
     * @param dockerfile relative to {@code context}
     * @param context a folder inside the project; empty for the whole project
     * @param target can be null
     */
    public record Build(String dockerfile, String context, String target, Map<String, String> arguments) {}

    public record Setup(String name, List<String> command) {}

    public static final String FILE = ".devcontainer/devcontainer.json";

    private static final List<String> UNSAFE =
            List.of("privileged", "capAdd", "securityOpt", "mounts", "workspaceMount", "runArgs", "initializeCommand");
    private static final List<String> NOT_SUPPORTED_YET = List.of("dockerFile", "dockerComposeFile", "overrideFeatureInstallOrder");
    private static final List<String> SETUP =
            List.of("onCreateCommand", "updateContentCommand", "postCreateCommand", "postStartCommand");
    private static final List<String> NO_EFFECT =
            List.of("postAttachCommand", "containerUser", "remoteUser", "workspaceFolder");

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .build();

    public static DevContainer parse(String content) {
        JsonNode root;
        try {
            root = JSON.readTree(content);
        } catch (JacksonException e) {
            throw new InvalidConfigException(FILE, List.of("not valid JSON: " + e.getOriginalMessage()));
        }
        List<String> problems = new ArrayList<>();
        for (String name : UNSAFE) {
            JsonNode value = root.path(name);
            boolean harmless = value.isMissingNode() || value.isNull()
                    || (value.isBoolean() && !value.asBoolean())
                    || (value.isContainer() && value.isEmpty());
            if (!harmless) {
                problems.add("'" + name + "' is not allowed, because it could weaken the container's isolation");
            }
        }
        for (String name : NOT_SUPPORTED_YET) {
            if (root.has(name)) {
                problems.add("'" + name + "' is not supported yet");
            }
        }
        String image = root.path("image").asString("");
        Build build = root.has("build") ? build(root.path("build"), problems) : null;
        if (image.isBlank() == (build == null)) {
            problems.add("exactly one of 'image' and 'build' is required");
        }
        if (!image.isBlank() && !IMAGE.matcher(image).matches()) {
            problems.add("'image' is not an image's name");
        }
        List<Feature> features = features(root.path("features"), problems);
        List<String> warnings = new ArrayList<>();
        for (String name : NO_EFFECT) {
            if (root.has(name)) {
                warnings.add("'" + name + "' in " + FILE + " has no effect");
            }
        }
        Map<String, String> environment = new TreeMap<>();
        for (String name : List.of("containerEnv", "remoteEnv")) {
            root.path(name).forEachEntry((variable, value) -> {
                if (value.asString("").contains("${")) {
                    warnings.add("'" + variable + "' in " + FILE + " refers to another variable, so it is left out");
                } else {
                    environment.put(variable, value.asString(""));
                }
            });
        }
        List<Setup> setup = new ArrayList<>();
        for (String name : SETUP) {
            addSetup(name, root.path(name), setup, problems);
        }
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(FILE, problems);
        }
        return new DevContainer(image.isBlank() ? null : image, build, features, environment, setup, warnings);
    }

    private static Build build(JsonNode node, List<String> problems) {
        if (!node.path("options").isEmpty()) {
            problems.add("'build.options' is not allowed, because it could weaken the isolation of the build");
        }
        Path folder = Path.of(FILE).getParent();
        Path context = folder.resolve(node.path("context").asString(".")).normalize();
        Path dockerfile = folder.resolve(node.path("dockerfile").asString("Dockerfile")).normalize();
        if (context.startsWith("..") || context.isAbsolute() || dockerfile.isAbsolute()
                || context.relativize(dockerfile).startsWith("..")) {
            problems.add("'build.dockerfile' must be inside 'build.context', and that inside the project");
            return null;
        }
        String target = node.path("target").asString(null);
        if (target != null && !STAGE.matcher(target).matches()) {
            problems.add("'build.target' is not a stage's name");
        }
        Map<String, String> arguments = new TreeMap<>();
        node.path("args").forEachEntry((name, value) -> arguments.put(name, value.asString("")));
        return new Build(context.relativize(dockerfile).toString(), context.toString(),
                target, arguments);
    }

    /** Each is given options, or a text that stands for its version. */
    private static List<Feature> features(JsonNode node, List<String> problems) {
        if (!node.isMissingNode() && !node.isObject()) {
            problems.add("'features' must be an object");
        }
        List<Feature> features = new ArrayList<>();
        node.forEachEntry((reference, given) -> {
            Map<String, String> options = new TreeMap<>();
            if (given.isString()) {
                options.put("version", given.asString());
            } else {
                given.forEachEntry((name, value) -> options.put(name, value.asString("")));
            }
            features.add(new Feature(reference, options));
        });
        return features;
    }

    /** A command is a text for the shell, a list for no shell, or several named commands. */
    private static void addSetup(String name, JsonNode value, List<Setup> setup, List<String> problems) {
        if (value.isString()) {
            setup.add(new Setup(name, List.of("/bin/sh", "-c", value.asString())));
        } else if (value.isArray() && !value.isEmpty()) {
            List<String> command = new ArrayList<>();
            value.forEach(word -> command.add(word.asString("")));
            setup.add(new Setup(name, command));
        } else if (value.isObject()) {
            value.forEachEntry((part, command) -> addSetup(name + " " + part, command, setup, problems));
        } else if (!value.isMissingNode() && !value.isNull()) {
            problems.add("'" + name + "' must be a text or a list");
        }
    }
}
