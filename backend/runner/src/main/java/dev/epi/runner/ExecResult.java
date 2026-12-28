package dev.epi.runner;

public record ExecResult(int exitCode, boolean timedOut) {

    public boolean succeeded() {
        return exitCode == 0 && !timedOut;
    }
}
