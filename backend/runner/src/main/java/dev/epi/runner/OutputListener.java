package dev.epi.runner;

@FunctionalInterface
public interface OutputListener {

    enum Stream { STDOUT, STDERR }

    void onOutput(Stream stream, byte[] data);
}
