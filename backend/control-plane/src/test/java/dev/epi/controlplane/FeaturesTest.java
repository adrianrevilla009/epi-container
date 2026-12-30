package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.epi.runner.RunnerException;
import dev.epi.schema.DevContainer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A registry that behaves as public ones do: it asks for a token, and keeps the files elsewhere. */
class FeaturesTest {

    @TempDir Path temp;

    private HttpServer registry;
    private String host;
    private final Map<String, byte[]> answers = new LinkedHashMap<>();
    private final java.util.List<String> seenAtStorage = new java.util.ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        host = "localhost:" + registry.getAddress().getPort();
        registry.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            int status = 200;
            byte[] body = answers.getOrDefault(path, new byte[0]);
            if (path.equals("/token")) {
                body = "{\"token\":\"for-anyone\"}".getBytes(StandardCharsets.UTF_8);
            } else if (path.startsWith("/v2/") && !"Bearer for-anyone".equals(authorization)) {
                exchange.getResponseHeaders().add("WWW-Authenticate",
                        "Bearer realm=\"http://" + host + "/token\",service=\"s\",scope=\"pull\"");
                status = 401;
            } else if (path.startsWith("/v2/") && path.contains("/blobs/")) {
                // Another name for the same machine stands for the other host.
                exchange.getResponseHeaders().add("Location",
                        "http://127.0.0.1:" + registry.getAddress().getPort() + "/storage" + path);
                status = 307;
            } else if (path.startsWith("/storage")) {
                seenAtStorage.add(String.valueOf(authorization));
                body = answers.get(path.substring("/storage".length()));
            } else if (!answers.containsKey(path)) {
                status = 404;
            }
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        registry.start();
    }

    @AfterEach
    void stop() {
        registry.stop(0);
    }

    private void publish(String name, String metadata) throws IOException {
        byte[] layer = tar(Map.of("./devcontainer-feature.json", metadata, "./install.sh", "#!/bin/sh\n",
                "../outside", "no"));
        String digest = "sha256:" + HexFormat.of().formatHex(ProjectArchive.sha256().digest(layer));
        answers.put("/v2/all/" + name + "/manifests/1",
                ("{\"layers\":[{\"digest\":\"" + digest + "\"}]}").getBytes(StandardCharsets.UTF_8));
        answers.put("/v2/all/" + name + "/blobs/" + digest, layer);
    }

    private static byte[] tar(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                byte[] content = file.getValue().getBytes(StandardCharsets.UTF_8);
                var entry = new TarArchiveEntry(file.getKey(), true);
                entry.setSize(content.length);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private Map<String, String> add(List<DevContainer.Feature> features) throws IOException {
        Path context = temp.resolve("context.tar");
        Files.write(context, new byte[0]);
        new Features(Set.of(host)).add(features, context, temp.resolve("no-project"), "node:22", null, null, false, List.of());
        var files = new LinkedHashMap<String, String>();
        try (var tar = new TarArchiveInputStream(Files.newInputStream(context))) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                files.put(entry.getName(), new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }

    private DevContainer.Feature feature(String name, Map<String, String> options) {
        return new DevContainer.Feature(host + "/all/" + name + ":1", options);
    }

    @Test
    void aMachineWithRootGetsSudoAndDockerBeforeAnyFeature() throws IOException {
        publish("tool", "{}");
        Path context = temp.resolve("context.tar");
        Files.write(context, new byte[0]);
        new Features(Set.of(host)).add(List.of(feature("tool", Map.of())), context, temp.resolve("no-project"),
                "ubuntu:24.04", null, null, true,
                List.of(new Tools.Installed("A tool", Map.of("HERE", "/a"), Map.of("install.sh", new byte[0]))));
        try (var tar = new TarArchiveInputStream(Files.newInputStream(context))) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                if (entry.getName().equals(".epi-features/Dockerfile")) {
                    String text = new String(tar.readAllBytes(), StandardCharsets.UTF_8);
                    assertThat(text).contains("sudo docker.io iptables", "/etc/sudoers.d/epi");
                    assertThat(text.indexOf("sudo docker.io")).isLessThan(text.indexOf("COPY .epi-features/0/"));
                    assertThat(text.indexOf("COPY .epi-features/0/")).isLessThan(text.indexOf("ENV HERE=\"/a\""));
                    assertThat(text).contains("COPY .epi-features/tool-0/ /tmp/epi-features/tool-0/\n");
                    return;
                }
            }
        }
        throw new AssertionError("There is no Dockerfile");
    }

    @Test
    void downloadsFeaturesAndPutsThemInTheOrderTheyAskFor() throws IOException {
        publish("second", "{\"installsAfter\": [\"" + host + "/all/first\"], \"options\": {\"version\": {\"default\": \"lts\"}}}");
        publish("first", "{\"containerEnv\": {\"A\": \"say \\\"x\\\"\"}}");

        var files = add(List.of(feature("second", Map.of("odd-name", "it's")), feature("first", Map.of())));

        assertThat(files.get(".epi-features/Dockerfile")).startsWith("FROM node:22\nUSER root\n")
                .contains("ENV A=\"say \\\"x\\\"\"\nCOPY .epi-features/0/");
        assertThat(files.get(".epi-features/1/devcontainer-features.env"))
                .contains("VERSION='lts'\n", "ODD_NAME='it'\\''s'\n", "_REMOTE_USER=root\n");
        assertThat(files.keySet()).noneMatch(name -> name.contains("outside"));
        assertThat(seenAtStorage).containsOnly("null");
    }

    @Test
    void refusesWhatWouldWeakenIsolationAndOtherRegistries() throws IOException {
        publish("docker", "{\"privileged\": true}");
        publish("breaks-out", "{\"containerEnv\": {\"A\": \"x\\nADD http://127.0.0.1/ /\"}}");

        assertThatThrownBy(() -> add(List.of(feature("docker", Map.of())))).isInstanceOf(RunnerException.class)
                .hasMessageContaining("needs 'privileged'");
        assertThatThrownBy(() -> add(List.of(feature("breaks-out", Map.of())))).isInstanceOf(RunnerException.class)
                .hasMessageContaining("can't be used");
        assertThatThrownBy(() -> add(List.of(new DevContainer.Feature("internal.example/a/b:1", Map.of()))))
                .hasMessageContaining("only fetched from");
    }
}
