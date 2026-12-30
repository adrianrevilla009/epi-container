package dev.epi.controlplane;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets only callers with the token in, except on {@link InternalPort}. The backend creates it on its first start,
 * in a file that only the current user can read, and the CLI reads it from there. On AWS it comes from Secrets
 * Manager, in the variable {@code EPI_TOKEN}. Browsers get {@link Sessions}.
 */
@Component
class ApiToken extends OncePerRequestFilter {

    static final String LOGIN = "/login";
    static final String SCHEME = "Bearer ";
    static final String SESSION_PROTOCOL = "epi.session.";
    /** The app's own files, which hold nothing private. Everything else needs a token, so a new address can't be forgotten. */
    private static final Pattern APP = Pattern.compile("/|/index\\.html|/assets/[A-Za-z0-9_-][A-Za-z0-9._-]*");

    private final byte[] expected;
    private final InternalPort internalPort;
    private final Sessions sessions;

    ApiToken(EpiProperties properties, InternalPort internalPort, Sessions sessions) throws IOException {
        this.internalPort = internalPort;
        this.sessions = sessions;
        String given = System.getenv("EPI_TOKEN");
        expected = (SCHEME + (given == null ? readOrCreate(properties.tokenFile()) : given)).getBytes(StandardCharsets.UTF_8);
    }

    private static String readOrCreate(Path file) throws IOException {
        if (Files.notExists(file)) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            Files.createDirectories(file.toAbsolutePath().getParent());
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            Files.writeString(file, HexFormat.of().formatHex(random),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        }
        String token = Files.readString(file).strip();
        if (token.length() < 32) {
            throw new IllegalStateException("The token in " + file + " is too short. Delete the file to get a new one.");
        }
        return token;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean internal = request.getRequestURI().startsWith(InternalPort.PATH);
        if (internal != internalPort.received(request)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (internal) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src data:; font-src 'self';"
                        + " base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        if (!isPublic(request) && !isAllowed(request.getHeader("Authorization")) && !isAllowedWebSocket(request)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isPublic(HttpServletRequest request) {
        return switch (request.getMethod()) {
            case "GET", "HEAD" -> APP.matcher(request.getRequestURI()).matches();
            case "POST" -> request.getRequestURI().equals(LOGIN);
            default -> false;
        };
    }

    private boolean isAllowed(String header) {
        return header != null && header.startsWith(SCHEME)
                && (MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))
                        || sessions.isValid(header.substring(SCHEME.length())));
    }

    /**
     * A browser can't add a header to a WebSocket. The app names its session as a protocol instead,
     * which a page from another address can't know.
     */
    private boolean isAllowedWebSocket(HttpServletRequest request) {
        String offered = request.getHeader("Sec-WebSocket-Protocol");
        if (offered == null || !"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
            return false;
        }
        return Arrays.stream(offered.split(","))
                .map(String::strip)
                .anyMatch(protocol -> protocol.startsWith(SESSION_PROTOCOL)
                        && sessions.isValid(protocol.substring(SESSION_PROTOCOL.length())));
    }

    /** Error pages are produced by a second pass through the filters, which must not turn into another error. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return true;
    }
}
