package dev.epi.controlplane;

import dev.epi.runner.OutputListener;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Turns Claude Code's event stream, one JSON object on each line, into a log that people can follow. */
final class AiOutput implements OutputListener {

    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX_LINE = 4 << 20;
    private static final double MAX_COST = 10_000;
    private static final int MAX_DETAIL = 200;
    /** What says most about a tool call, in the order to look for it. */
    private static final List<String> DETAILS = List.of("command", "file_path", "path", "pattern", "url", "description");

    private final OutputListener log;
    private final Consumer<BigDecimal> cost;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();

    /** @param cost gets what each session says it cost, in US dollars */
    AiOutput(OutputListener log, Consumer<BigDecimal> cost) {
        this.log = log;
        this.cost = cost;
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
            reportCost(event);
        } catch (JacksonException notAnEvent) {
            readable = text;
        }
        if (!readable.isBlank()) {
            log.onOutput(Stream.STDOUT, (readable.strip() + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Claude Code calculates this itself. It runs in the container, so the number is only as honest as the project. */
    private void reportCost(JsonNode event) {
        double dollars = event.path("total_cost_usd").asDouble(0);
        if (event.path("type").asString("").equals("result") && dollars > 0 && dollars < MAX_COST) {
            cost.accept(BigDecimal.valueOf(dollars));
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
