package dev.epi.obfuscator;

import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** What one AI request used, as the provider counts it, from a whole answer or from the events of a streamed one. */
final class Usage {

    private String model;
    private final String own;
    private long input;
    private long output;
    private long cacheWrite;
    private long cacheWriteHour;
    private long cacheRead;

    /**
     * @param requested the model that was asked for, in case the answer names none
     * @param own the name of one of the person's own models, whatever the answer says; or null
     */
    Usage(String requested, String own) {
        this.own = own;
        this.model = requested;
    }

    /** Takes a whole message, or one event of a stream. Later counts replace earlier ones. */
    void read(JsonNode json) {
        JsonNode message = json.path("type").asString("").equals("message_start") ? json.path("message") : json;
        model = message.path("model").asString(model);
        JsonNode usage = message.path("usage");
        input = usage.path("input_tokens").asLong(input);
        output = usage.path("output_tokens").asLong(output);
        cacheRead = usage.path("cache_read_input_tokens").asLong(cacheRead);
        long written = usage.path("cache_creation_input_tokens").asLong(cacheWrite + cacheWriteHour);
        cacheWriteHour = usage.path("cache_creation").path("ephemeral_1h_input_tokens").asLong(cacheWriteHour);
        cacheWrite = Math.max(0, written - cacheWriteHour);
    }

    long output() {
        return output;
    }

    /** @return what to tell the backend, or nothing if the answer counted no tokens */
    Map<String, Object> report(String run) {
        if (input + output + cacheWrite + cacheWriteHour + cacheRead == 0) {
            return Map.of();
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("run", run);
        report.put("model", own == null ? model : own);
        report.put("own", own != null);
        report.put("input", input);
        report.put("output", output);
        report.put("cacheWrite", cacheWrite);
        report.put("cacheWriteHour", cacheWriteHour);
        report.put("cacheRead", cacheRead);
        return report;
    }
}
