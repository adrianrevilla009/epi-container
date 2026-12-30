package dev.epi.obfuscator;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** How one AI request went: how long each part of it took, and what went wrong. Nothing of what was said is in here. */
final class Measured {

    /** Who ended a request that got no complete answer. */
    enum By { PROVIDER, EPI, CALLER }

    /** What the provider calls an error, such as rate_limit_error. Anything else is not repeated. */
    private static final Pattern ERROR_NAME = Pattern.compile("[a-z_]{1,40}");

    private final long start = System.nanoTime();
    private long sent;
    private long first;
    private By failedBy;
    private String error;
    private int status;

    String model = "unknown";
    boolean own;
    Map<Detector.Kind, Integer> hidden = Map.of();
    int signs;
    /** Null if there was no answer. */
    Usage usage;

    /** Everything until here was Epi's own work. */
    void sent() {
        sent = System.nanoTime();
    }

    void answered(int status) {
        this.status = status;
        if (status >= 400) {
            failed(By.PROVIDER, "status_" + status);
        }
    }

    /** Looks for the first piece of the answer itself, and for an error. */
    void read(JsonNode json) {
        String type = json.path("type").asString("");
        if (first == 0 && (type.equals("content_block_start") || type.equals("content_block_delta") || json.has("content"))) {
            first = System.nanoTime();
        }
        if (type.equals("error")) {
            String name = json.path("error").path("type").asString("");
            failed(By.PROVIDER, ERROR_NAME.matcher(name).matches() ? name : "unknown_error");
        }
    }

    /** The newest reason counts, except that nobody can still stop what has failed already. */
    void failed(By by, String error) {
        if (by == By.CALLER && failedBy != null) {
            return;
        }
        this.failedBy = by;
        this.error = error;
    }

    boolean isSent() {
        return sent != 0;
    }

    Map<String, Object> report(String run, String path) {
        long end = System.nanoTime();
        var report = new LinkedHashMap<String, Object>();
        report.put("run", run);
        report.put("model", model);
        report.put("own", own);
        // Others are lists of models and counts of tokens, which are much quicker.
        report.put("message", path.split("\\?")[0].equals("/v1/messages"));
        report.put("status", status);
        report.put("failedBy", failedBy);
        report.put("error", error);
        report.put("epiMillis", millis(start, sent == 0 ? end : sent));
        report.put("firstMillis", first == 0 ? null : millis(sent, first));
        report.put("answerMillis", sent == 0 ? null : millis(sent, end));
        report.put("outputTokens", usage == null ? 0 : usage.output());
        report.put("hidden", hidden);
        report.put("signs", signs);
        return report;
    }

    private static long millis(long from, long to) {
        return (to - from) / 1_000_000;
    }
}
