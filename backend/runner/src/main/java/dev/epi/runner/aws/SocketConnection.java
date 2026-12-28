package dev.epi.runner.aws;

import dev.epi.runner.Connection;
import dev.epi.runner.RunnerException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A connection to the agent over a WebSocket. */
final class SocketConnection implements Connection, WebSocket.Listener {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Logger log = LoggerFactory.getLogger(SocketConnection.class);

    private final Connection.Listener listener;
    private final AtomicBoolean over = new AtomicBoolean();
    private WebSocket socket;

    private SocketConnection(Connection.Listener listener) {
        this.listener = listener;
    }

    /** @param protocols the first one and the others, which carry what a browser can't put in headers */
    static SocketConnection open(HttpClient http, URI address, List<String> protocols, Connection.Listener listener) {
        var connection = new SocketConnection(listener);
        try {
            connection.socket = http.newWebSocketBuilder()
                    .connectTimeout(WAIT)
                    .subprotocols(protocols.getFirst(), protocols.subList(1, protocols.size()).toArray(String[]::new))
                    .buildAsync(address, connection)
                    .join();
        } catch (CompletionException e) {
            throw new RunnerException("Could not reach the container: " + e.getCause().getMessage(), e);
        }
        return connection;
    }

    /** One at a time, and only when the one before has gone, so that a slow container holds the sender back. */
    @Override
    public synchronized void send(byte[] data) {
        if (over.get()) {
            return;
        }
        try {
            socket.sendBinary(ByteBuffer.wrap(data), true).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.debug("Could not send to a container", e);
            end();
        }
    }

    @Override
    public void close() {
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").whenComplete((sent, problem) -> socket.abort());
        end();
    }

    private void end() {
        if (over.compareAndSet(false, true)) {
            listener.ended();
        }
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket from, ByteBuffer data, boolean last) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        if (!over.get()) {
            listener.received(bytes);
        }
        from.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket from, int status, String reason) {
        end();
        return null;
    }

    @Override
    public void onError(WebSocket from, Throwable problem) {
        log.debug("Lost the connection to a container", problem);
        end();
    }
}
