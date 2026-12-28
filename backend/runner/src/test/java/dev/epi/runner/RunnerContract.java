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
        runner().list().forEach(container -> runner().destroy(container.id()));
    }

    protected String create(Duration lifetime) {
        return runner().create(new ContainerSpec(UUID.randomUUID(), image(), 1, 256L << 20, lifetime));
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
        var spec = new ContainerSpec(UUID.randomUUID(), image(), 1, 256L << 20, LIFETIME);
        String container = runner().create(spec);
        assertThat(runner().list()).containsExactly(new ContainerInfo(container, spec.runId()));
        runner().destroy(container);
        assertThat(runner().list()).isEmpty();
        runner().destroy(container); // a second time is fine
    }

    @Test
    void failsClearlyWhenTheContainerIsDestroyedDuringACommand() {
        String container = create(LIFETIME);
        assertThatThrownBy(() -> runner().exec(container,
                Command.shell("echo started; sleep 60", Map.of(), Duration.ofSeconds(60)),
                (stream, data) -> CompletableFuture.runAsync(() -> runner().destroy(container))))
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
