package dev.epi.runner.docker;

import static org.assertj.core.api.Assertions.assertThat;

import dev.epi.runner.Runner;
import dev.epi.runner.RunnerContract;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DockerRunnerTest extends RunnerContract {

    private static DockerRunner runner;

    @BeforeAll
    static void connect() {
        runner = new DockerRunner(UUID.randomUUID());
        runner.checkEngine();
    }

    @AfterAll
    static void disconnect() throws IOException {
        runner.close();
    }

    @Override
    protected Runner runner() {
        return runner;
    }

    @Override
    protected String image() {
        return "alpine:3.22";
    }

    @Test
    void leavesTheContainersOfAnotherInstallationAlone() throws IOException {
        create(LIFETIME);
        try (var other = new DockerRunner(UUID.randomUUID())) {
            assertThat(other.list()).isEmpty();
        }
    }

    @Test
    void hasNoAccessToTheComputersFilesOrToDocker() {
        String container = create(LIFETIME);
        assertThat(sh(container, "ls /var/run/docker.sock /run/docker.sock").result().succeeded()).isFalse();
        assertThat(sh(container, "ls /sys/class/net").stdout()).isEqualTo("lo\n");
    }

    @ParameterizedTest
    @CsvSource({"29.10.2,true", "26.0.0,true", "25.0.5,true", "25.0.4,false", "24.0.9,false", "23.0.11,true",
        "23.0.10,false", "20.10.27,false", "'',false"})
    void knowsWhichDockerVersionsAreSafe(String version, boolean safe) {
        assertThat(DockerVersion.isSafe(version)).isEqualTo(safe);
    }
}
