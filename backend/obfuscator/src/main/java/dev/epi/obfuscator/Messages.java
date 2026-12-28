package dev.epi.obfuscator;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/** Applies {@link Placeholders} to the parts of Anthropic's Messages API that hold text. */
final class Messages {

    static final JsonMapper JSON = new JsonMapper();

    /** Names and ids of the API itself. Changing them would break the request. */
    private static final Set<String> PROTOCOL = Set.of("type", "id", "tool_use_id", "role", "model", "media_type",
            "cache_control", "stop_reason", "file_id");

    private final Placeholders placeholders;
    /** The held back end of each content block that is being streamed. */
    private final Map<Integer, Held> held = new HashMap<>();

    private record Held(String deltaType, String field, String text) {}

    Messages(Placeholders placeholders) {
        this.placeholders = placeholders;
    }

    void hide(ObjectNode request) {
        for (String field : new String[] {"system", "messages", "tools"}) {
            if (request.has(field)) {
                request.set(field, change(request.get(field), placeholders::hide));
            }
        }
    }

    JsonNode restore(JsonNode answer) {
        return change(answer, text -> placeholders.restore(text, UnaryOperator.identity()));
    }

    private static JsonNode change(JsonNode node, UnaryOperator<String> how) {
        if (node.isString()) {
            return StringNode.valueOf(how.apply(node.asString()));
        }
        if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, change(array.get(i), how));
            }
        } else if (node instanceof ObjectNode object && !isUntouchable(object)) {
            for (String name : object.propertyNames().toArray(String[]::new)) {
                JsonNode value = object.get(name);
                // Inside a tool's input, these names are ordinary data.
                boolean input = name.equals("input") && object.path("type").asString("").endsWith("tool_use");
                if (input && value instanceof ObjectNode fields) {
                    fields.propertyNames().forEach(field -> fields.set(field, changeAll(fields.get(field), how)));
                } else if (!PROTOCOL.contains(name)) {
                    object.set(name, change(value, how));
                }
            }
        }
        return node;
    }

    private static JsonNode changeAll(JsonNode node, UnaryOperator<String> how) {
        if (node.isString()) {
            return StringNode.valueOf(how.apply(node.asString()));
        }
        if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, changeAll(array.get(i), how));
            }
        } else if (node instanceof ObjectNode object) {
            object.propertyNames().forEach(name -> object.set(name, changeAll(object.get(name), how)));
        }
        return node;
    }

    /**
     * Thinking is signed by the provider, which refuses it if a character changed. It is therefore
     * left alone in both directions, and so contains placeholders at most. Files are not text.
     */
    private static boolean isUntouchable(ObjectNode object) {
        return switch (object.path("type").asString("")) {
            case "thinking", "redacted_thinking", "base64" -> true;
            default -> false;
        };
    }

    /**
     * Restores one event of a streamed answer.
     *
     * @return the data of the events to send instead, in order
     */
    List<JsonNode> restoreEvent(JsonNode event) {
        int index = event.path("index").asInt(-1);
        switch (event.path("type").asString("")) {
            case "content_block_delta" -> {
                ObjectNode delta = (ObjectNode) event.get("delta");
                String type = delta.path("type").asString("");
                String field = switch (type) {
                    case "text_delta" -> "text";
                    case "input_json_delta" -> "partial_json";
                    default -> null;
                };
                if (field == null) {
                    return List.of(event);
                }
                Held before = held.remove(index);
                String text = (before == null ? "" : before.text()) + delta.path(field).asString("");
                int end = Placeholders.startOfUnfinished(text);
                if (end < text.length()) {
                    held.put(index, new Held(type, field, text.substring(end)));
                }
                delta.put(field, restored(type, text.substring(0, end)));
                return List.of(event);
            }
            case "content_block_stop" -> {
                Held rest = held.remove(index);
                if (rest == null) {
                    return List.of(event);
                }
                ObjectNode last = JSON.createObjectNode().put("type", "content_block_delta").put("index", index);
                last.putObject("delta").put("type", rest.deltaType()).put(rest.field(), restored(rest.deltaType(), rest.text()));
                return List.of(last, event);
            }
            default -> {
                return List.of(event);
            }
        }
    }

    private String restored(String deltaType, String text) {
        return placeholders.restore(text, deltaType.equals("input_json_delta") ? Messages::insideJsonText : UnaryOperator.identity());
    }

    /** A tool's input is streamed as pieces of JSON, so a value in it needs its quotes and line breaks escaped. */
    private static String insideJsonText(String value) {
        String quoted = JSON.writeValueAsString(value);
        return quoted.substring(1, quoted.length() - 1);
    }
}
