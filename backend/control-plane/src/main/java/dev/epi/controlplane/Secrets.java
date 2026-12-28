package dev.epi.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The real values of secrets, from lines like {@code NAME=value}. On your computer they are in a file outside
 * every repository, which is read each time, so that a change needs no restart. On AWS, Secrets Manager
 * puts them into the variable {@code EPI_SECRETS}, and there is no file.
 */
@Component
class Secrets {

    /** Only the AI route uses this one. A project can't request it as a secret. */
    static final String AI_KEY = "ANTHROPIC_API_KEY";

    /** Starts the names of tokens for git servers, which containers never get either. See {@link GitServer}. */
    static final String GIT_TOKEN = "GIT_TOKEN_";

    private final Path file;
    private final String variable;

    @Autowired
    Secrets(EpiProperties properties) {
        // Not one of the properties, because Spring would replace a "${" in a value.
        this(properties.secretsFile(), System.getenv("EPI_SECRETS"));
    }

    /** @param variable null to read the file */
    Secrets(Path file, String variable) {
        this.file = file;
        this.variable = variable;
    }

    Optional<String> find(String name) {
        return Optional.ofNullable(read().get(name));
    }

    /** @throws BadRequestException if there is no such secret */
    String get(String name) {
        return find(name).orElseThrow(() -> new BadRequestException(
                "The secret " + name + " is missing. Add a line " + name + "=... to "
                        + (variable == null ? "~/.epi/secrets" : "Epi's secret in AWS Secrets Manager, and restart Epi")));
    }

    private Map<String, String> read() {
        Map<String, String> values = new HashMap<>();
        if (variable == null && Files.notExists(file)) {
            return values;
        }
        try {
            for (String line : variable == null ? Files.readAllLines(file) : variable.lines().toList()) {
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
