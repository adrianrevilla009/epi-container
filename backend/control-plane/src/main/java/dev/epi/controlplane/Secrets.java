package dev.epi.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The real values of secrets, from a file outside every repository with lines like {@code NAME=value}.
 * It is read each time, so that a change needs no restart and values stay in memory only while in use.
 */
@Component
class Secrets {

    /** Only the AI route uses this one. A project can't request it as a secret. */
    static final String AI_KEY = "ANTHROPIC_API_KEY";

    /** Starts the names of tokens for git servers, which containers never get either. See {@link GitServer}. */
    static final String GIT_TOKEN = "GIT_TOKEN_";

    private final Path file;

    Secrets(EpiProperties properties) {
        this.file = properties.secretsFile();
    }

    Optional<String> find(String name) {
        return Optional.ofNullable(read().get(name));
    }

    /** @throws BadRequestException if there is no such secret */
    String get(String name) {
        return find(name).orElseThrow(() -> new BadRequestException(
                "The secret " + name + " is missing. Add a line " + name + "=... to ~/.epi/secrets"));
    }

    private Map<String, String> read() {
        Map<String, String> values = new HashMap<>();
        if (Files.notExists(file)) {
            return values;
        }
        try {
            for (String line : Files.readAllLines(file)) {
                int split = line.indexOf('=');
                if (split > 0 && !line.startsWith("#")) {
                    String value = line.substring(split + 1).strip();
                    if (!value.isEmpty()) {
                        values.put(line.substring(0, split).strip(), value);
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the secrets file", e);
        }
        return values;
    }
}
