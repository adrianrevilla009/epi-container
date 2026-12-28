package dev.epi.controlplane;

import dev.epi.runner.Connection;
import dev.epi.runner.RunnerException;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

/**
 * The way into a running workspace, for the CLI and the app: a WebSocket that carries bytes to the
 * machine's SSH server or to one of its terminals, both ways. Browsers only connect from the app's own
 * address, and like every caller only with a token (see {@link ApiToken}).
 */
@Configuration
@EnableWebSocket
class WorkspaceSocket implements WebSocketConfigurer {

    static final String PROTOCOL = "epi";
    private static final Pattern PATH = Pattern.compile("/v1/workspaces/([a-z0-9-]+)/connect");
    private static final Pattern TERMINAL = Pattern.compile("terminal=([a-zA-Z0-9][a-zA-Z0-9_-]{0,31})");
    private static final int MAX_MESSAGE = 1 << 20;
    private static final Logger log = LoggerFactory.getLogger(WorkspaceSocket.class);

    private final Workspaces workspaces;

    WorkspaceSocket(Workspaces workspaces) {
        this.workspaces = workspaces;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(new Handler(), "/v1/workspaces/*/connect");
    }

    private final class Handler extends BinaryWebSocketHandler implements SubProtocolCapable {

        @Override
        public List<String> getSubProtocols() {
            return List.of(PROTOCOL);
        }

        @Override
        public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
            socket.setBinaryMessageSizeLimit(MAX_MESSAGE);
            try {
                open(socket);
            } catch (BadRequestException | RunnerException e) {
                socket.close(CloseStatus.POLICY_VIOLATION.withReason(shortened(e.getMessage())));
            }
        }

        private void open(WebSocketSession socket) {
            URI address = socket.getUri();
            Matcher name = PATH.matcher(address.getPath());
            if (!name.matches()) {
                throw new BadRequestException("There is nothing here");
            }
            RunService.Machine machine = workspaces.machine(name.group(1));
            boolean ssh = "ssh".equals(address.getQuery());
            Matcher terminal = TERMINAL.matcher(address.getQuery() == null ? "" : address.getQuery());
            if (!ssh && !terminal.matches()) {
                throw new BadRequestException("Say 'ssh' or 'terminal=name'");
            }
            // Only an SSH connection counts as use by itself. A terminal counts when something happens in it.
            if (ssh) {
                machine.session().connected();
            }
            boolean[] counted = {ssh};
            Runnable over = () -> {
                synchronized (counted) {
                    if (counted[0]) {
                        counted[0] = false;
                        machine.session().disconnected();
                    }
                }
            };
            try {
                Connection connection = machine.runner().connect(machine.container(),
                        ssh ? List.of("ssh") : List.of("attach", terminal.group(1)), new Connection.Listener() {
                            @Override
                            public void received(byte[] data) {
                                try {
                                    socket.sendMessage(new BinaryMessage(data));
                                } catch (IOException | IllegalStateException e) {
                                    log.debug("A client is gone", e);
                                }
                            }

                            @Override
                            public void ended() {
                                over.run();
                                try {
                                    socket.close(CloseStatus.NORMAL);
                                } catch (IOException e) {
                                    log.debug("Could not close a connection", e);
                                }
                            }
                        });
                socket.getAttributes().put("connection", connection);
                socket.getAttributes().put("over", over);
            } catch (RuntimeException e) {
                over.run();
                throw e;
            }
        }

        @Override
        protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
            if (socket.getAttributes().get("connection") instanceof Connection connection) {
                byte[] data = new byte[message.getPayloadLength()];
                message.getPayload().get(data);
                connection.send(data);
            }
        }

        @Override
        public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
            if (socket.getAttributes().get("connection") instanceof Connection connection) {
                connection.close();
                ((Runnable) socket.getAttributes().get("over")).run();
            }
        }

        /** The reason of a WebSocket's end is limited to 123 bytes. */
        private static String shortened(String reason) {
            return reason.length() > 120 ? reason.substring(0, 120) : reason;
        }
    }
}
