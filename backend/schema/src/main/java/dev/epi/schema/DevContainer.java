package dev.epi.schema;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The part of {@code devcontainer.json} that Epi uses today: the image.
 * Settings that would weaken isolation are refused, not ignored, so that nobody
 * believes they are in effect.
 *
 * @param warnings settings that are accepted but have no effect yet
 */
public record DevContainer(String image, List<String> warnings) {

    public static final String FILE = ".devcontainer/devcontainer.json";

    private static final List<String> UNSAFE =
            List.of("privileged", "capAdd", "securityOpt", "mounts", "workspaceMount", "runArgs", "initializeCommand");
    private static final List<String> NOT_SUPPORTED_YET = List.of("build", "dockerFile", "dockerComposeFile", "features");
    private static final List<String> NO_EFFECT_YET = List.of(
            "onCreateCommand", "updateContentCommand", "postCreateCommand", "postStartCommand", "postAttachCommand",
            "containerEnv", "remoteEnv", "containerUser", "remoteUser", "workspaceFolder");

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
                problems.add("'" + name + "' is not supported yet; use 'image'");
            }
        }
        String image = root.path("image").asString("");
        if (image.isBlank()) {
            problems.add("'image' is required");
        }
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(FILE, problems);
        }
        List<String> warnings = NO_EFFECT_YET.stream()
                .filter(root::has)
                .map(name -> "'" + name + "' in " + FILE + " has no effect yet")
                .toList();
        return new DevContainer(image, warnings);
    }
}
