package dev.epi.runner;

/** A live connection to a program in a container, in both directions. */
public interface Connection extends AutoCloseable {

    /** Who hears what the program sends. Both are called from one thread at a time. */
    interface Listener {
        void received(byte[] data);

        /** The program ended or the connection broke. Also after {@link Connection#close()}. */
        void ended();
    }

    /** Sends bytes to the program. Does nothing once the connection has ended. */
    void send(byte[] data);

    @Override
    void close();
}
