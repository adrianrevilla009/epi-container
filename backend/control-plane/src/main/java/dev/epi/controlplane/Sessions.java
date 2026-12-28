package dev.epi.controlplane;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Lets browsers in. Whoever has the backend's token gets a session, directly or with a link
 * that works once. The browser never stores the token itself, which has no end.
 */
@Component
class Sessions {

    private static final Duration SESSION = Duration.ofHours(12);
    private static final Duration CODE = Duration.ofMinutes(2);

    private final JdbcClient db;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> codes = new ConcurrentHashMap<>();

    Sessions(JdbcClient db) {
        this.db = db;
    }

    /** @return a code for one login within the next minutes */
    String createCode() {
        codes.values().removeIf(end -> end.isBefore(Instant.now()));
        String code = randomText();
        codes.put(code, Instant.now().plus(CODE));
        return code;
    }

    /** @return a new session, or nothing if the code is wrong, used or too old */
    Optional<String> redeem(String code) {
        Instant end = codes.remove(code);
        return end == null || end.isBefore(Instant.now()) ? Optional.empty() : Optional.of(create());
    }

    String create() {
        db.sql("delete from sessions where expires_at < now()").update();
        String session = randomText();
        db.sql("insert into sessions (token_hash, expires_at) values (?, ?)")
                .params(hash(session), Instant.now().plus(SESSION).atOffset(ZoneOffset.UTC))
                .update();
        return session;
    }

    boolean isValid(String session) {
        return db.sql("select exists (select from sessions where token_hash = ? and expires_at > now())")
                .param(hash(session)).query(Boolean.class).single();
    }

    void end(String session) {
        db.sql("delete from sessions where token_hash = ?").param(hash(session)).update();
    }

    private String randomText() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] hash(String session) {
        return ProjectArchive.sha256().digest(session.getBytes(StandardCharsets.UTF_8));
    }
}
