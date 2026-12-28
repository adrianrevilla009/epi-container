package dev.epi.controlplane;

import dev.epi.controlplane.RunStore.LogStream;
import dev.epi.runner.OutputListener;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** Writes one run's log and stops storing a project's output once it reaches the limit. */
final class RunLog {

    private final RunStore store;
    private final UUID run;
    private long remaining;

    RunLog(RunStore store, UUID run, long limit) {
        this.store = store;
        this.run = run;
        this.remaining = limit;
    }

    void note(String message) {
        store.addLog(run, LogStream.EPI, (message + "\n").getBytes(StandardCharsets.UTF_8));
    }

    void output(OutputListener.Stream stream, byte[] data) {
        output(stream == OutputListener.Stream.STDOUT ? LogStream.STDOUT : LogStream.STDERR, data);
    }

    private synchronized void output(LogStream stream, byte[] data) {
        if (remaining <= 0) {
            return;
        }
        int kept = (int) Math.min(remaining, data.length);
        store.addLog(run, stream, kept == data.length ? data : Arrays.copyOf(data, kept));
        remaining -= data.length;
        if (remaining <= 0) {
            note("The log is full. Further output is not stored.");
        }
    }
}
