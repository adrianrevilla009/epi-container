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
import java.util.HexFormat;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets only callers with the token in, except on {@link InternalPort}. The backend creates it on its first start,
 * in a file that only the current user can read, and the CLI reads it from there.
 */
@Component
class ApiToken extends OncePerRequestFilter {

    private final byte[] expected;
    private final InternalPort internalPort;

    ApiToken(EpiProperties properties, InternalPort internalPort) throws IOException {
        this.internalPort = internalPort;
        expected = ("Bearer " + readOrCreate(properties.tokenFile())).getBytes(StandardCharsets.UTF_8);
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
        String header = request.getHeader("Authorization");
        if (header == null || !MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        chain.doFilter(request, response);
    }

    /** Error pages are produced by a second pass through the filters, which must not turn into another error. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return true;
    }
}
