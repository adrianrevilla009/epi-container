package dev.epi.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What every runner must do. A new runner gets a test class that extends this one. */
public abstract class RunnerContract {

    protected static final Duration LIFETIME = Duration.ofMinutes(5);

    @TempDir
    Path temp;

    protected abstract Runner runner();

    protected abstract String image();

    @AfterEach
    void destroyEverything() {
        runner().list().forEach(runner()::destroy);
    }

    protected String create(Duration lifetime) {
        return create(UUID.randomUUID(), lifetime);
    }

    private String create(UUID run, Duration lifetime) {
        return runner().create(new ContainerSpec(run, image(), 1, 256L << 20, lifetime, false, Map.of(), Map.of()));
    }

    protected record Outcome(ExecResult result, String stdout, String stderr) {}

    protected Outcome sh(String container, String script) {
        return sh(container, script, Map.of(), Duration.ofSeconds(30));
    }

    protected Outcome sh(String container, String script, Map<String, String> environment, Duration timeout) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        ExecResult result = runner().exec(container, Command.shell(script, environment, timeout),
                (stream, data) -> (stream == OutputListener.Stream.STDOUT ? stdout : stderr).writeBytes(data));
        return new Outcome(result, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
    }

    @Test
    void runsCommandsAndReportsTheirResult() {
        String container = create(LIFETIME);
        Outcome outcome = sh(container, "pwd; echo \"$GREETING\"; echo bad >&2; exit 3",
                Map.of("GREETING", "hello"), Duration.ofSeconds(30));
        assertThat(outcome.result()).isEqualTo(new ExecResult(3, false));
        assertThat(outcome.stdout()).isEqualTo("/workspace\nhello\n");
        assertThat(outcome.stderr()).isEqualTo("bad\n");
    }

    @Test
    void editsFiles() {
        String container = create(LIFETIME);
        sh(container, "echo ñandú >note.txt");
        assertThat(edit(container, "read", "{\"path\": \"note.txt\"}")).contains("\"text\":\"ñandú\\n\"");
        String large = "x".repeat(1_500_000);
        assertThat(edit(container, "write", "{\"path\": \"large.txt\", \"text\": \"" + large + "\"}")).contains("version");
        assertThat(edit(container, "read", "{\"path\": \"large.txt\"}")).contains(large);
        assertThat(edit(container, "read", "{\"path\": \"gone.txt\"}")).contains("\"problem\":\"It does not exist");
        assertThatThrownBy(() -> edit(container, "unknown", "{}")).isInstanceOf(RunnerException.class).hasMessageContaining("404");
    }

    private String edit(String container, String action, String request) {
        return new String(runner().edit(container, action, request.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }

    @Test
    void buildsAnImageOnce() throws IOException {
        Path context = temp.resolve("context.tar");
        String dockerfile = "FROM " + image() + "\nARG WORD\nRUN echo \"$WORD\" > /built && ! wget -T 3 -q -O- http://1.1.1.1\n";
        try (var tar = new TarArchiveOutputStream(Files.newOutputStream(context))) {
            byte[] content = dockerfile.getBytes(StandardCharsets.UTF_8);
            var entry = new TarArchiveEntry("Dockerfile");
            entry.setSize(content.length);
            tar.putArchiveEntry(entry);
            tar.write(content);
            tar.closeArchiveEntry();
        }
        var build = new ImageBuild(UUID.randomUUID(), UUID.randomUUID().toString(), context, "Dockerfile", null,
                Map.of("WORD", "hello"), null, 1, 256L << 20, Duration.ofMinutes(1));
        var output = new ByteArrayOutputStream();
        String image = runner().build(build, (stream, data) -> output.writeBytes(data));
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("RUN echo");

        output.reset();
        assertThat(runner().build(build, (stream, data) -> output.writeBytes(data))).isEqualTo(image);
        assertThat(output.size()).isZero();
        String script = "folder/" + "long".repeat(30) + "/script";
        String container = runner().create(new ContainerSpec(
                UUID.randomUUID(), image, 1, 256L << 20, LIFETIME, false, Map.of("COLOUR", "blue"),
                Map.of("note", "read me".getBytes(StandardCharsets.UTF_8),
                        script, "#!/bin/sh\necho; echo in a folder".getBytes(StandardCharsets.UTF_8))));
        assertThat(sh(container, "cat /built; echo $COLOUR; cd " + ContainerSpec.FILES + "; cat note; ./" + script).stdout())
                .isEqualTo("hello\nblue\nread me\nin a folder\n");
    }

    @Test
    void sendsOutputWhileTheCommandIsStillRunning() {
        String container = create(LIFETIME);
        var firstOutput = new CompletableFuture<Long>();
        runner().exec(container, Command.shell("echo now; sleep 3", Map.of(), Duration.ofSeconds(30)),
                (stream, data) -> firstOutput.complete(System.nanoTime()));
        assertThat(Duration.ofNanos(System.nanoTime() - firstOutput.join())).isGreaterThan(Duration.ofSeconds(2));
    }

    @Test
    void endsACommandThatTakesTooLong() {
        String container = create(LIFETIME);
        assertThat(sh(container, "sleep 60", Map.of(), Duration.ofSeconds(1)).result().timedOut()).isTrue();
        assertThat(sh(container, "echo still usable").stdout()).isEqualTo("still usable\n");
    }

    @Test
    void movesFilesInAndOut() throws IOException {
        String container = create(LIFETIME);
        // Large and not compressible, so that it takes more than one read.
        byte[] data = new byte[5 << 20];
        new java.util.Random(1).nextBytes(data);
        runner().upload(container, archive(Map.of("in/data.bin", data)));
        assertThat(sh(container, "mkdir out && cp in/data.bin out/ && ln -s /etc/passwd out/link").result().succeeded())
                .isTrue();

        Path results = temp.resolve("results.tar.gz");
        runner().download(container, List.of("out/", "missing"), 10 << 20, results);
        Map<String, byte[]> files = read(results);
        assertThat(files).containsOnlyKeys("out/data.bin");
        assertThat(files.get("out/data.bin")).isEqualTo(data);
    }

    @Test
    void movesAWorkspaceToAnotherContainer() throws IOException {
        String first = create(LIFETIME);
        sh(first, "mkdir -p a/.git && echo '#!/bin/sh' > a/run && chmod +x a/run && ln -s a/run link && ln -s /nowhere broken");
        Path saved = temp.resolve("saved.tar.gz");
        runner().saveWorkspace(first, 1 << 20, saved);

        String second = create(LIFETIME);
        runner().upload(second, saved);
        assertThat(sh(second, "test -x a/run && readlink link && readlink broken").stdout()).isEqualTo("a/run\n/nowhere\n");
    }

    @Test
    void refusesResultsThatAreTooLarge() {
        String container = create(LIFETIME);
        sh(container, "head -c 2000 /dev/zero > big");
        assertThatThrownBy(() -> runner().download(container, List.of("big"), 1000, temp.resolve("r")))
                .isInstanceOf(RunnerException.class)
                .hasMessageContaining("larger");
    }

    @Test
    void pausesAndContinuesWhereItStopped() throws InterruptedException {
        String container = create(LIFETIME);
        var ticks = new AtomicInteger();
        var command = CompletableFuture.supplyAsync(() -> runner().exec(container,
                Command.shell("for i in $(seq 30); do echo $i; sleep 0.1; done", Map.of(), Duration.ofSeconds(60)),
                (stream, data) -> ticks.incrementAndGet()));
        while (ticks.get() == 0) {
            Thread.sleep(20);
        }
        runner().pause(container);
        Thread.sleep(500);
        int whenPaused = ticks.get();
        Thread.sleep(1000);
        assertThat(ticks).hasValue(whenPaused);
        runner().resume(container);
        assertThat(command.join().succeeded()).isTrue();
        assertThat(ticks.get()).isGreaterThan(whenPaused);
    }

    @Test
    void hasNoWayToReachANetwork() {
        String container = create(LIFETIME);
        assertThat(sh(container, "wget -T 3 -q -O- http://1.1.1.1").result().succeeded()).isFalse();
        assertThat(sh(container, "timeout 5 nslookup example.com").result().succeeded()).isFalse();
    }

    @Test
    void runsWithoutPrivileges() {
        String container = create(LIFETIME);
        assertThat(sh(container, "id -u").stdout()).isNotEqualTo("0\n");
        assertThat(sh(container, "grep CapEff /proc/self/status").stdout()).endsWith("0000000000000000\n");
        assertThat(sh(container, "grep CapBnd /proc/self/status").stdout()).endsWith("0000000000000000\n");
        assertThat(sh(container, "echo x > /epi/agent").result().succeeded()).isFalse();
    }

    @Test
    void listsAndDestroysContainers() {
        UUID run = UUID.randomUUID();
        create(run, LIFETIME);
        assertThat(runner().list()).containsExactly(run);
        runner().destroy(run);
        assertThat(runner().list()).isEmpty();
        runner().destroy(run); // a second time is fine

        // A run that was saved continues in a new container.
        String next = create(run, LIFETIME);
        assertThat(sh(next, "echo again").stdout()).isEqualTo("again\n");
    }

    @Test
    void failsClearlyWhenTheContainerIsDestroyedDuringACommand() {
        UUID run = UUID.randomUUID();
        String container = create(run, LIFETIME);
        assertThatThrownBy(() -> runner().exec(container,
                Command.shell("echo started; sleep 60", Map.of(), Duration.ofSeconds(60)),
                (stream, data) -> CompletableFuture.runAsync(() -> runner().destroy(run))))
                .isInstanceOf(RunnerException.class);
    }

    @Test
    void containersEndByThemselves() throws InterruptedException {
        create(Duration.ofSeconds(3));
        for (int i = 0; i < 100 && !runner().list().isEmpty(); i++) {
            Thread.sleep(100);
        }
        assertThat(runner().list()).isEmpty();
    }

    private Path archive(Map<String, byte[]> files) throws IOException {
        Path file = temp.resolve("upload.tar.gz");
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(Files.newOutputStream(file)))) {
            for (var item : files.entrySet()) {
                var entry = new TarArchiveEntry(item.getKey());
                entry.setSize(item.getValue().length);
                tar.putArchiveEntry(entry);
                tar.write(item.getValue());
                tar.closeArchiveEntry();
            }
        }
        return file;
    }

    private static Map<String, byte[]> read(Path archive) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        try (var tar = new TarArchiveInputStream(new GzipCompressorInputStream(Files.newInputStream(archive)))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                files.put(entry.getName(), tar.readAllBytes());
            }
        }
        return files;
    }
}
