package dev.epi.controlplane;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Who may look at which web app in a workspace. An app gets an address of its own, such as
 * {@code 8080-demo.localhost}, so that the browser keeps its pages, which an AI may have written, apart from
 * Epi's. A link that works once turns into a cookie for that address alone. See {@link PreviewFilter}.
 *
 * <p>This is kept in memory: after a restart of the backend, a person opens the preview from Epi again.
 */
@Component
class Previews {

    private static final Duration CODE = Duration.ofMinutes(2);
    private static final Duration GRANT = Duration.ofHours(12);
    private static final Duration KEEP_IDLE = Duration.ofSeconds(15);
    private static final int MOST_IDLE = 6; // as many as a browser opens at once
    /** The agent's own. It refuses them too. */
    private static final List<Integer> AGENT_PORTS = List.of(7070, 7071);

    /** @param session the browser session that asked for it, with which it ends. Null for the CLI, which has none */
    record Grant(UUID workspace, String name, int port, String session, Instant end) {}

    private record Target(String container, int port) {}

    private record Idle(PreviewConnection connection, Instant since) {}

    private final Workspaces workspaces;
    private final Sessions sessions;
    private final SecureRandom random = new SecureRandom();
    /** By the hash of the code or of the cookie. */
    private final Map<String, Grant> codes = new ConcurrentHashMap<>();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    /** Connections that wait for the next request. To open one takes longer than most answers of an app. */
    private final Map<Target, Deque<Idle>> idle = new ConcurrentHashMap<>();

    Previews(Workspaces workspaces, Sessions sessions) {
        this.workspaces = workspaces;
        this.sessions = sessions;
    }

    /**
     * @param token what the caller logged in with
     * @return a code that opens the preview once
     */
    String createCode(String name, int port, String token) {
        if (port < 1 || port > 65535 || AGENT_PORTS.contains(port)) {
            throw new BadRequestException("Port " + port + " can't be previewed");
        }
        workspaces.machine(name); // says so if it is not running
        String session = sessions.isValid(token) ? token : null;
        String code = randomText();
        codes.put(hash(code), new Grant(workspaces.id(name), name, port, session, Instant.now().plus(CODE)));
        return code;
    }

    /** @return the value of a cookie for the preview of this name and port, or nothing if the code is not for it */
    Optional<String> redeem(String code, String name, int port) {
        Grant grant = codes.remove(hash(code));
        if (grant == null || !fits(grant, name, port)) {
            return Optional.empty();
        }
        String cookie = randomText();
        grants.put(hash(cookie), new Grant(grant.workspace(), name, port, grant.session(), Instant.now().plus(GRANT)));
        return Optional.of(cookie);
    }

    boolean isAllowed(String cookie, String name, int port) {
        Grant grant = grants.get(hash(cookie));
        return grant != null && fits(grant, name, port);
    }

    private boolean fits(Grant grant, String name, int port) {
        return grant.name().equals(name) && grant.port() == port && grant.end().isAfter(Instant.now())
                && (grant.session() == null || sessions.isValid(grant.session()))
                && workspaces.isStill(name, grant.workspace()); // and not another one that has the name now
    }

    static Duration lifetime() {
        return GRANT;
    }

    /** @return one that waits, or else a new one */
    PreviewConnection connect(RunService.Machine machine, int port) {
        Deque<Idle> waiting = idle.get(new Target(machine.container(), port));
        if (waiting != null) {
            synchronized (waiting) {
                while (!waiting.isEmpty()) {
                    PreviewConnection connection = waiting.pop().connection();
                    if (connection.isOpen()) {
                        return connection;
                    }
                }
            }
        }
        return new PreviewConnection(listener ->
                machine.runner().connect(machine.container(), List.of("preview", String.valueOf(port)), listener));
    }

    /** Takes back a connection whose last answer was read to its end. */
    void release(RunService.Machine machine, int port, PreviewConnection connection) {
        boolean[] kept = {false};
        idle.compute(new Target(machine.container(), port), (target, before) -> {
            Deque<Idle> waiting = before == null ? new ArrayDeque<>() : before;
            synchronized (waiting) {
                if (connection.isOpen() && waiting.size() < MOST_IDLE) {
                    waiting.push(new Idle(connection, Instant.now()));
                    kept[0] = true;
                }
            }
            return waiting;
        });
        if (!kept[0]) {
            connection.close();
        }
    }

    @Scheduled(fixedDelay = 5000)
    void forgetWhatIsOver() {
        Instant now = Instant.now();
        codes.values().removeIf(grant -> grant.end().isBefore(now));
        grants.values().removeIf(grant -> grant.end().isBefore(now));
        var over = new ArrayList<PreviewConnection>();
        for (Target target : List.copyOf(idle.keySet())) {
            idle.computeIfPresent(target, (key, waiting) -> {
                synchronized (waiting) {
                    waiting.removeIf(each -> {
                        boolean old = !each.connection().isOpen() || each.since().plus(KEEP_IDLE).isBefore(now);
                        if (old) {
                            over.add(each.connection());
                        }
                        return old;
                    });
                    return waiting.isEmpty() ? null : waiting;
                }
            });
        }
        over.forEach(PreviewConnection::close);
    }

    private String randomText() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String hash(String secret) {
        return HexFormat.of().formatHex(ProjectArchive.sha256().digest(secret.getBytes(StandardCharsets.UTF_8)));
    }
}
