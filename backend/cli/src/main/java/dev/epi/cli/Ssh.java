package dev.epi.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * SSH into a workspace with the SSH program of this computer. It runs "epi ssh-proxy", which carries
 * the bytes to the backend, so no port is open anywhere and there are no keys to look after.
 */
final class Ssh {

    private Ssh() {}

    /** Options that both "epi ssh" and the printed configuration use. */
    static List<String> options(String name) {
        String epi = System.getenv().getOrDefault("EPI_COMMAND", "epi");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        return List.of(
                "ProxyCommand \"" + epi + "\" ssh-proxy " + name,
                "User epi",
                // The host key is new on every start, and who answers is certain without it: only the backend can.
                "StrictHostKeyChecking no",
                "UserKnownHostsFile " + (windows ? "NUL" : "/dev/null"),
                "LogLevel ERROR");
    }

    static int run(String name, List<String> extra, List<String> command) throws IOException, InterruptedException {
        var arguments = new ArrayList<>(List.of("ssh"));
        options(name).forEach(option -> arguments.addAll(List.of("-o", option)));
        arguments.addAll(extra);
        arguments.add("epi-" + name);
        arguments.addAll(command);
        return new ProcessBuilder(arguments).inheritIO().start().waitFor();
    }

    /** Carries bytes between stdin and stdout and the workspace, until either side ends. */
    static void proxy(Backend backend, String name, InputStream in, OutputStream out)
            throws IOException, InterruptedException {
        var over = new CompletableFuture<String>();
        WebSocket socket = backend.ssh(name, new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                try {
                    out.write(bytes);
                    out.flush();
                } catch (IOException e) {
                    over.complete("");
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int status, String reason) {
                over.complete(status == WebSocket.NORMAL_CLOSURE ? "" : reason);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                over.complete(String.valueOf(error.getMessage()));
            }
        });
        Thread.ofPlatform().daemon().start(() -> {
            byte[] buffer = new byte[32 * 1024];
            try {
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                    socket.sendBinary(ByteBuffer.wrap(Arrays.copyOf(buffer, n)), true).join();
                }
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
            } catch (IOException | RuntimeException e) {
                over.complete("");
            }
        });
        String problem = over.join();
        if (!problem.isEmpty()) {
            throw new IOException(LogPrinter.withoutControlCharacters(problem));
        }
    }
}
