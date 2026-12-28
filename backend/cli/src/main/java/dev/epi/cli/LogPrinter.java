package dev.epi.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Shows a run's log and remembers how far it got. */
final class LogPrinter {

    private static final Pattern COLOURS = Pattern.compile("\u001b\\[[0-9;?]*[@-~]");

    private final Backend backend;
    private final UUID run;
    private long last;

    LogPrinter(Backend backend, UUID run) {
        this.backend = backend;
        this.run = run;
    }

    /** Only shows what comes from now on. */
    void skipOld() throws IOException, InterruptedException {
        for (JsonNode page = backend.logs(run, last); !page.isEmpty(); page = backend.logs(run, last)) {
            last = page.get(page.size() - 1).path("id").asLong();
        }
    }

    /** @return whether there was something new */
    boolean printNew() throws IOException, InterruptedException {
        long before = last;
        for (JsonNode page = backend.logs(run, last); !page.isEmpty(); page = backend.logs(run, last)) {
            for (JsonNode entry : page) {
                last = entry.path("id").asLong();
                byte[] data = withoutControlCharacters(entry.path("data").binaryValue());
                switch (entry.path("stream").asString()) {
                    case "EPI" -> {
                        System.err.print("[epi] ");
                        System.err.write(data);
                    }
                    case "STDERR" -> System.err.write(data);
                    default -> System.out.write(data);
                }
            }
            System.out.flush();
            System.err.flush();
        }
        return last > before;
    }

    static String withoutControlCharacters(String text) {
        return new String(withoutControlCharacters(text.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }

    /**
     * Output comes from code that is not trusted, and control characters could change what
     * the terminal shows or does. Line breaks and tabs stay; colours are lost.
     */
    static byte[] withoutControlCharacters(byte[] data) {
        // Latin-1 gives each byte its own character, so nothing gets lost on the way.
        String text = COLOURS.matcher(new String(data, StandardCharsets.ISO_8859_1)).replaceAll("");
        var clean = new ByteArrayOutputStream(data.length);
        for (byte value : text.getBytes(StandardCharsets.ISO_8859_1)) {
            boolean control = (value >= 0 && value < 0x20) || value == 0x7f;
            if (!control || value == '\n' || value == '\t' || value == '\r') {
                clean.write(value);
            }
        }
        return clean.toByteArray();
    }
}
