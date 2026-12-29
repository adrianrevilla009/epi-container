package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What does not need the database. The rest is in {@link ControlPlaneTest}. */
class VaultTest {

    @TempDir
    Path directory;

    @Test
    void refusesWhatCouldNotBeASecret() {
        var vault = new Vault(null, directory.resolve("vault-key"));
        for (String name : new String[] {null, "", "lower", "1ST", "A B"}) {
            assertThatThrownBy(() -> vault.put(null, name, "value")).as("%s", name).isInstanceOf(BadRequestException.class);
        }
        for (String value : new String[] {null, "  ", "two\nlines"}) {
            assertThatThrownBy(() -> vault.put(null, "NAME", value)).isInstanceOf(BadRequestException.class);
        }
        assertThat(Files.exists(directory.resolve("vault-key"))).isFalse();
    }
}
