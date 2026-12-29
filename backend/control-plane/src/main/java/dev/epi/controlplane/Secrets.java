package dev.epi.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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
    private final Vault vault;

    @Autowired
    Secrets(EpiProperties properties, Vault vault) {
        // Not one of the properties, because Spring would replace a "${" in a value.
        this(properties.secretsFile(), System.getenv("EPI_SECRETS"), vault);
    }

    /** @param variable null to read the file */
    Secrets(Path file, String variable) {
        this(file, variable, null);
    }

    private Secrets(Path file, String variable, Vault vault) {
        this.file = file;
        this.variable = variable;
        this.vault = vault;
    }

    /**
     * The workspace's own secret comes first, then one from the vault that is for all, then the file.
     *
     * @param workspace null for a run that belongs to none
     */
    Optional<String> find(String name, UUID workspace) {
        Optional<String> entered = vault == null ? Optional.empty() : vault.find(workspace, name);
        return entered.or(() -> Optional.ofNullable(read().get(name)));
    }

    List<String> vaultValues(UUID workspace) {
        return vault == null ? List.of() : vault.values(workspace);
    }

    /** @return what to do about it if there is no such secret, or nothing if there is one */
    Optional<String> missing(String name, UUID workspace) {
        return find(name, workspace).isPresent() ? Optional.empty() : Optional.of(
                "The secret " + name + " is missing. Add it under "
                        + (workspace == null ? "Secrets" : "the workspace's secrets") + " in the app, or "
                        + "as a line " + name + "=... to "
                        + (variable == null ? "~/.epi/secrets" : "Epi's secret in AWS Secrets Manager, and restart Epi"));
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
