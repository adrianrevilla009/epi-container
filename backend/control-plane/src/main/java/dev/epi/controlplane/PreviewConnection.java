package dev.epi.controlplane;

import dev.epi.runner.Connection;
import dev.epi.runner.QueueInputStream;
import dev.epi.runner.RunnerException;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Speaks HTTP/1.1 with the agent in a container, which passes the requests on to an app there. The answers come
 * from the agent's own HTTP server, so only what that one writes has to be understood. But project code can
 * interfere with the agent, so nothing here may grow or wait without a limit.
 */
final class PreviewConnection implements AutoCloseable {

    private static final int LARGEST_HEAD = 256 * 1024;
    /** After this long without a byte, an app's answer is given up. Nothing else notices that the browser left. */
    private static final Duration PATIENCE = Duration.ofMinutes(10);

    record Header(String name, String value) {}

    record Head(int status, List<Header> headers) {

        /** @return the first value, or null */
        String value(String name) {
            return headers.stream().filter(header -> header.name().equalsIgnoreCase(name)).map(Header::value)
                    .findFirst().orElse(null);
        }
    }

    private final QueueInputStream received = new QueueInputStream();
    private final InputStream in = new BufferedInputStream(received, 32 * 1024);
    private final Connection connection;
    private volatile boolean open = true;

    PreviewConnection(Function<Connection.Listener, Connection> connect) {
        received.setPatience(PATIENCE);
        connection = connect.apply(new Connection.Listener() {
            @Override
            public void received(byte[] data) {
                received.add(data); // waits if the browser is slower than the app
            }

            @Override
            public void ended() {
                open = false;
                received.close();
            }
        });
    }

    boolean isOpen() {
        return open;
    }

    void send(byte[] data) throws IOException {
        if (!open) {
            throw new EOFException("The connection has ended");
        }
        try {
            connection.send(data);
        } catch (RunnerException e) {
            throw new IOException(e);
        }
    }

    /** Sends a request's body whose length is not known. */
    void sendChunked(InputStream body) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        for (int n = body.read(buffer); n >= 0; n = body.read(buffer)) {
            if (n > 0) {
                var chunk = new ByteArrayOutputStream(n + 16);
                chunk.writeBytes((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                chunk.write(buffer, 0, n);
                chunk.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
                send(chunk.toByteArray());
            }
        }
        send("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    void send(InputStream body, long length) throws IOException {
        for (long left = length; left > 0; ) {
            byte[] part = body.readNBytes((int) Math.min(left, 32 * 1024));
            if (part.length == 0) {
                throw new EOFException("The request ended early");
            }
            send(part);
            left -= part.length;
        }
    }

    /** @return the head of the next answer that is more than a sign of life */
    Head readHead() throws IOException {
        while (true) {
            String[] first = readLine(LARGEST_HEAD).split(" ", 3);
            if (first.length < 2 || !first[0].startsWith("HTTP/1.") || !first[1].matches("[1-9][0-9]{2}")) {
                throw new IOException("This is not an HTTP answer");
            }
            int status = Integer.parseInt(first[1]);
            var headers = new ArrayList<Header>();
            int left = LARGEST_HEAD;
            for (String line = readLine(left); !line.isEmpty(); line = readLine(left)) {
                left -= line.length() + 1;
                int colon = line.indexOf(':');
                if (colon < 1) {
                    throw new IOException("This is not an HTTP header");
                }
                headers.add(new Header(line.substring(0, colon), line.substring(colon + 1).strip()));
            }
            if (status >= 200 || status == 101) {
                return new Head(status, headers);
            }
        }
    }

    /** Copies an answer's body as it arrives, and leaves the connection ready for the next request. */
    void copyBody(Head head, OutputStream to) throws IOException {
        try {
            if ("chunked".equalsIgnoreCase(head.value("Transfer-Encoding"))) {
                for (long size = chunkSize(); size > 0; size = chunkSize()) {
                    copy(size, to);
                    readLine(2);
                }
                while (!readLine(LARGEST_HEAD).isEmpty()) {
                    // Headers after the body, which hardly any browser looks at.
                }
            } else if (head.value("Content-Length") != null) {
                copy(Long.parseLong(head.value("Content-Length")), to);
            } else {
                copyAll(to);
            }
        } catch (NumberFormatException e) {
            throw new IOException("This is not an HTTP body", e);
        }
    }

    private long chunkSize() throws IOException {
        return Long.parseLong(readLine(1024).split(";", 2)[0].strip(), 16);
    }

    private void copy(long length, OutputStream to) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        for (long left = length; left > 0; ) {
            int n = in.read(buffer, 0, (int) Math.min(left, buffer.length));
            if (n < 0) {
                throw new EOFException("The answer ended early");
            }
            pass(buffer, n, to);
            left -= n;
        }
    }

    /** Copies everything until the connection ends, such as what goes over a WebSocket. */
    void copyAll(OutputStream to) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
            pass(buffer, n, to);
        }
        open = false;
    }

    private void pass(byte[] buffer, int length, OutputStream to) throws IOException {
        to.write(buffer, 0, length);
        if (in.available() == 0) {
            to.flush(); // the app may take its time for the rest, as with events for a page
        }
    }

    /** A WebSocket can be silent for as long as it wants, because both ends notice when the other is gone. */
    void waitForever() {
        received.setPatience(Duration.ofNanos(Long.MAX_VALUE));
    }

    private String readLine(int limit) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int each = in.read(); each != '\n'; each = in.read()) {
            if (each < 0) {
                throw new EOFException("The answer ended early");
            }
            if (line.size() >= limit) {
                throw new IOException("The answer has a line that is too long");
            }
            line.write(each);
        }
        String text = line.toString(StandardCharsets.ISO_8859_1);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
    }

    @Override
    public void close() {
        open = false;
        received.close(); // so that nobody waits to add to it
        connection.close();
    }
}
