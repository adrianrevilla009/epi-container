package dev.epi.controlplane;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Tells the AI programs in a container, through their variables, where the AI is and which model to start with. */
final class AiPrograms {

    private static final JsonMapper JSON = new JsonMapper();
    /** What Claude Code uses for its own small jobs, and for "/model opus" and the like. */
    private static final List<String> FAMILIES = List.of("OPUS", "SONNET", "HAIKU", "FABLE");
    private static final int MAX_ANSWER = 32_000;

    /** Folders of plugins that Claude Code loads, with colons between them. */
    static final String CLAUDE_PLUGINS = "CLAUDE_CODE_PLUGIN_DIRS";
    private static final String OPENCODE = "OPENCODE_CONFIG_CONTENT";

    private AiPrograms() {}

    /**
     * @param address the AI route, with http://
     * @param choice the model to start with; empty for the programs' own default
     * @param own the person's own models
     * @param localOnly whether only those can be used
     * @param skills what the person ticked
     */
    static Map<String, String> environment(String address, String choice, List<Models.Model> own, boolean localOnly,
            Skills.Ticked skills) {
        Map<String, String> environment = new TreeMap<>();
        Optional<Models.Model> chosen = own.stream().filter(model -> model.name().equals(choice)).findFirst();
        if (!choice.isEmpty()) {
            environment.put("ANTHROPIC_MODEL", choice);
        }
        chosen.ifPresent(model -> {
            FAMILIES.forEach(family -> environment.put("ANTHROPIC_DEFAULT_" + family + "_MODEL", choice));
            environment.put("CLAUDE_CODE_SUBAGENT_MODEL", choice);
            environment.put("CLAUDE_CODE_MAX_CONTEXT_TOKENS", String.valueOf(model.context()));
        });
        environment.put(OPENCODE, openCode(address, choice, own, chosen.isPresent(), localOnly,
                skills.folders()));
        // It would otherwise ask hosts that are not part of the AI route.
        environment.put("OPENCODE_DISABLE_MODELS_FETCH", "1");
        return environment;
    }

    /** The variables for the skills alone. A project can use an AI that it did not ask Epi for. */
    static Map<String, String> forSkills(Skills.Ticked skills) {
        if (skills.plugins().isEmpty()) {
            return Map.of();
        }
        ObjectNode config = JSON.createObjectNode();
        addSkills(config, skills.folders());
        return Map.of(CLAUDE_PLUGINS, String.join(":", skills.plugins()), OPENCODE, config.toString());
    }

    private static void addSkills(ObjectNode config, List<String> folders) {
        if (!folders.isEmpty()) {
            var paths = config.putObject("skills").putArray("paths");
            folders.forEach(paths::add);
        }
    }

    /** OpenCode reads the token from the variable that Claude Code uses too. */
    private static String openCode(String address, String choice, List<Models.Model> own, boolean isOwn, boolean localOnly,
            List<String> skillFolders) {
        ObjectNode config = JSON.createObjectNode().put("autoupdate", false).put("share", "disabled");
        var enabled = config.putArray("enabled_providers");
        if (!localOnly) {
            enabled.add("anthropic");
        }
        if (!own.isEmpty()) {
            enabled.add("epi");
        }
        addSkills(config, skillFolders);
        if (!choice.isEmpty()) {
            String name = (isOwn ? "epi/" : "anthropic/") + choice;
            config.put("model", name);
            if (isOwn) {
                config.put("small_model", name);
            }
        }
        ObjectNode providers = config.putObject("provider");
        providers.putObject("anthropic").set("options", options(address));
        ObjectNode epi = providers.putObject("epi").put("npm", "@ai-sdk/anthropic").put("name", "Your own models");
        epi.set("options", options(address));
        ObjectNode models = epi.putObject("models");
        own.forEach(model -> models.putObject(model.name()).put("name", model.name()).put("tool_call", true)
                .putObject("limit").put("context", model.context()).put("output", Math.min(MAX_ANSWER, model.context() / 4)));
        return JSON.writeValueAsString(config);
    }

    private static ObjectNode options(String address) {
        return JSON.createObjectNode().put("baseURL", address + "/v1").put("apiKey", "{env:ANTHROPIC_AUTH_TOKEN}");
    }
}
