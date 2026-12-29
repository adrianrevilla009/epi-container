package dev.epi.controlplane;

import dev.epi.runner.OutputListener;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Turns the event stream of Claude Code or OpenCode, one JSON object on each line, into a log that people can follow. */
final class AiOutput implements OutputListener {

    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX_LINE = 4 << 20;
    private static final int MAX_DETAIL = 200;
    /** What says most about a tool call, in the order to look for it. */
    private static final List<String> DETAILS = List.of("command", "file_path", "filePath", "path", "pattern", "url", "description");

    private final OutputListener log;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();

    AiOutput(OutputListener log) {
        this.log = log;
    }

    @Override
    public void onOutput(Stream stream, byte[] data) {
        if (stream != Stream.STDOUT) {
            log.onOutput(stream, data);
            return;
        }
        for (byte value : data) {
            if (value == '\n') {
                finish();
            } else if (line.size() < MAX_LINE) {
                line.write(value);
            }
        }
    }

    /** Writes what is left when the output ends. */
    void finish() {
        String text = line.toString(StandardCharsets.UTF_8);
        line.reset();
        String readable;
        try {
            JsonNode event = JSON.readTree(text);
            readable = describe(event);
        } catch (JacksonException notAnEvent) {
            readable = text;
        }
        if (!readable.isBlank()) {
            log.onOutput(Stream.STDOUT, (readable.strip() + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String describe(JsonNode event) {
        var text = new StringBuilder();
        switch (event.path("type").asString("")) {
            case "assistant" -> {
                for (JsonNode part : event.path("message").path("content")) {
                    switch (part.path("type").asString("")) {
                        case "text" -> text.append(part.path("text").asString("")).append('\n');
                        case "tool_use" -> text.append("> ").append(part.path("name").asString(""))
                                .append(detail(part.path("input"))).append('\n');
                        default -> { }
                    }
                }
            }
            case "result" -> {
                if (event.path("is_error").asBoolean(false)) {
                    text.append("The AI stopped: ").append(event.path("result").asString(event.path("subtype").asString("")));
                }
            }
            // The rest is OpenCode's.
            case "text" -> text.append(event.path("part").path("text").asString(""));
            case "tool_use" -> text.append("> ").append(event.path("part").path("tool").asString(""))
                    .append(detail(event.path("part").path("state").path("input")));
            case "error" -> {
                JsonNode error = event.path("error");
                text.append("The AI stopped: ").append(error.path("data").path("message").asString(error.path("name").asString("")));
            }
            default -> { }
        }
        return text.toString();
    }

    private static String detail(JsonNode input) {
        for (String name : DETAILS) {
            if (input.path(name).isString()) {
                String value = input.path(name).asString().replace('\n', ' ');
                return ": " + (value.length() > MAX_DETAIL ? value.substring(0, MAX_DETAIL) + "..." : value);
            }
        }
        return "";
    }
}
