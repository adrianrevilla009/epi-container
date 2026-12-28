package dev.epi.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Turns the agent's answer to an exec request, one JSON object per line, into output and a result. */
public final class ExecAnswer extends OutputStream {

    private static final int MAX_LINE = 1 << 20;

    private final JsonMapper json;
    private final OutputListener output;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private ExecResult result;
    private int count;

    ExecAnswer(JsonMapper json, OutputListener output) {
        this.json = json;
        this.output = output;
    }

    public boolean isComplete() {
        return result != null;
    }

    /** How many events arrived completely. */
    public int count() {
        return count;
    }

    /** For an answer that broke off and starts again after the last complete event. */
    public void forgetUnfinishedLine() {
        line.reset();
    }

    public ExecResult result() {
        if (result == null) {
            throw new RunnerException("The container stopped before the command finished");
        }
        return result;
    }

    @Override
    public void write(int value) throws IOException {
        write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
        int start = offset;
        for (int i = offset; i < offset + length; i++) {
            if (data[i] == '\n') {
                line.write(data, start, i - start);
                start = i + 1;
                handleLine();
            }
        }
        line.write(data, start, offset + length - start);
        if (line.size() > MAX_LINE) {
            throw new IOException("The container sent an answer that is too long");
        }
    }

    private void handleLine() throws IOException {
        JsonNode event;
        try {
            event = json.readTree(line.toByteArray());
            line.reset();
            switch (event.path("type").asString("")) {
                case "stdout" -> output.onOutput(OutputListener.Stream.STDOUT, event.path("data").binaryValue());
                case "stderr" -> output.onOutput(OutputListener.Stream.STDERR, event.path("data").binaryValue());
                case "exit" -> result = new ExecResult(
                        event.path("code").asInt(), event.path("timed_out").asBoolean(false));
                default -> throw new IOException("The container sent an unknown answer");
            }
            count++;
        } catch (JacksonException e) {
            throw new IOException("The container sent an unreadable answer", e);
        }
    }
}
