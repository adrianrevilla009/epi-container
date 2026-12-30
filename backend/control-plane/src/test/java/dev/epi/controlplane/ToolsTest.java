package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolsTest {

    private final Tools tools = new Tools();

    ToolsTest() throws IOException {}

    @Test
    void eachToolIsFetchedFromAHostThatItSaysAndIsPinned() {
        assertThat(tools.all()).hasSizeGreaterThan(10).allSatisfy(tool -> {
            assertThat(tool.versions()).isNotEmpty();
            for (Tools.Version version : tool.versions()) {
                String tick = version.name().isEmpty() ? tool.name() : tool.name() + ":" + version.name();
                assertThat(tools.checked(List.of(tick))).containsExactly(tick);
                Map<String, byte[]> files = tools.installed(List.of(tick)).getFirst().files();
                String[] lines = text(files, "files").split("\n");
                assertThat(lines).hasSizeGreaterThanOrEqualTo(2).allSatisfy(line -> {
                    assertThat(line).matches("(amd64|arm64) [0-9a-f]{64} [a-z.]+ https://[^ ']+");
                    assertThat(tool.hosts()).contains(URI.create(line.split(" ")[3]).getHost());
                });
                assertThat(text(files, "devcontainer-features.env")).matches("NAME='[a-z-]+'\nTITLE='[A-Za-z. ]+'\nBROWSER='[a-z]*'\n");
            }
        });
    }

    private static String text(Map<String, byte[]> files, String name) {
        return new String(files.get(name), StandardCharsets.UTF_8);
    }

    @Test
    void aTickSaysWhichVersionItMeans() {
        assertThat(tools.checked(null)).isEmpty();
        assertThat(tools.checked(List.of("java", "github", "github", "node:22"))).containsExactly("github", "java:25", "node:22");
        assertThatThrownBy(() -> tools.checked(List.of("gone"))).hasMessageContaining("no tool 'gone'");
        assertThatThrownBy(() -> tools.checked(List.of("java:8"))).hasMessageContaining("such as java:25");
        assertThatThrownBy(() -> tools.checked(List.of("github:2"))).hasMessageContaining("Write only github");
        assertThatThrownBy(() -> tools.checked(List.of("java:21", "java:17"))).hasMessageContaining("Only one version");
    }

    @Test
    void addsWhatTheTicksNeedToWhatTheProjectAsksFor() {
        var project = new EpiConfig.Requests(false, List.of("registry.npmjs.org", "one.test"), List.of());
        assertThat(tools.add(project, List.of())).isEqualTo(project);
        EpiConfig.Requests all = tools.add(project, List.of("claude-code", "github", "node"));
        assertThat(all.ai()).isTrue();
        assertThat(all.network()).contains("one.test", "api.github.com", "nodejs.org").doesNotHaveDuplicates();
        assertThat(all.secrets()).contains(new EpiConfig.Secret("GH_TOKEN", "api.github.com"));
    }
}
