package dev.epi.runner.docker;

import static org.assertj.core.api.Assertions.assertThat;

import dev.epi.runner.Command;
import dev.epi.runner.ContainerSpec;
import dev.epi.runner.Runner;
import dev.epi.runner.RunnerContract;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
        runner = new DockerRunner(UUID.randomUUID(), Map.of());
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
        try (var other = new DockerRunner(UUID.randomUUID(), Map.of())) {
            assertThat(other.list()).isEmpty();
        }
    }

    @Test
    void hasNoAccessToTheComputersFilesOrToDocker() {
        String container = create(LIFETIME);
        assertThat(sh(container, "ls /var/run/docker.sock /run/docker.sock").result().succeeded()).isFalse();
        assertThat(sh(container, "ls /sys/class/net").stdout()).isEqualTo("lo\n");
    }

    /** Here a plain container plays the gateway. The real one is tested in tests/end-to-end.sh. */
    @Test
    void reachesTheGatewayAndNothingElse() throws Exception {
        String gateway = "epi-test-gateway-" + UUID.randomUUID();
        docker("run", "-d", "--rm", "--name", gateway, image(), "sh", "-c", "while true; do printf 'HTTP/1.0 200 OK\\r\\n\\r\\nhi\\n' | nc -l -p 8080; done");
        // Something that listens on all of this computer's addresses.
        try (var onComputer = new java.net.ServerSocket(0);
                var withGateway = new DockerRunner(UUID.randomUUID(), Map.of(gateway, "epi-proxy"))) {
            UUID run = UUID.randomUUID();
            String container = withGateway.create(
                    new ContainerSpec(run, image(), 1, 256L << 20, LIFETIME, "a certificate"));
            try {
                assertThat(output(withGateway, container, "wget -T 3 -q -O- http://epi-proxy:8080/f")).isEqualTo("hi\n");
                assertThat(output(withGateway, container, "cat " + ContainerSpec.CERTIFICATES_FILE)).isEqualTo("a certificate");
                assertThat(output(withGateway, container, "wget -T 3 -q -O- http://1.1.1.1; timeout 5 nslookup -type=a example.com"))
                        .doesNotContain("Name:\texample.com");
                assertThat(output(withGateway, container, "ip route")).doesNotContain("default");
                // The first address of the network is where the computer itself would be.
                assertThat(output(withGateway, container, "a=$(ip -4 -o addr show eth0 | sed 's/.*inet \\([0-9.]*\\)\\.[0-9]*\\/.*/\\1.1/'); "
                        + "nc -w 3 $a " + onComputer.getLocalPort() + " </dev/null && echo open || echo closed")).isEqualTo("closed\n");
            } finally {
                withGateway.destroy(run);
            }
            assertThat(withGateway.list()).isEmpty();
        } finally {
            docker("rm", "-f", gateway);
        }
    }

    private static String output(Runner runner, String container, String script) {
        var out = new ByteArrayOutputStream();
        runner.exec(container, Command.shell(script, Map.of(), Duration.ofSeconds(30)), (stream, data) -> out.writeBytes(data));
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        assertThat(new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor()).isZero();
    }

    @ParameterizedTest
    @CsvSource({"29.10.2,true", "28.0.0,true", "27.5.1,false", "20.10.27,false", "'',false"})
    void knowsWhichDockerVersionsAreSafe(String version, boolean safe) {
        assertThat(DockerVersion.isSafe(version)).isEqualTo(safe);
    }
}
