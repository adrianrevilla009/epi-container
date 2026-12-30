package dev.epi.controlplane;

import dev.epi.runner.RunnerException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.coyote.CloseNowException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Answers everything under {@code PORT-WORKSPACE.localhost} from the app on that port of the workspace, and nothing
 * else there: Epi's own pages and API don't exist on these addresses. Browsers send them to this computer without
 * a name server.
 *
 * <p>First of all filters, because others read what the app should get, and set headers that are for Epi's pages.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class PreviewFilter extends OncePerRequestFilter {

    private static final String DOMAIN = ".localhost";
    private static final String OPEN = "/.epi-preview";
    private static final String COOKIE = "epi-preview";
    private static final Pattern NAME = Pattern.compile("([1-9][0-9]{0,4})-([a-z0-9][a-z0-9-]*)");
    private static final Pattern CODE = Pattern.compile("code=([0-9a-f]{64})");
    /** What is between two neighbours only. "Expect" was answered already. */
    private static final List<String> HOP_BY_HOP = List.of("connection", "keep-alive", "proxy-connection", "te", "trailer",
            "transfer-encoding", "upgrade", "expect", "content-length");
    private static final Logger log = LoggerFactory.getLogger(PreviewFilter.class);

    private final Previews previews;
    private final Workspaces workspaces;
    private final InternalPort internalPort;

    PreviewFilter(Previews previews, Workspaces workspaces, InternalPort internalPort) {
        this.previews = previews;
        this.workspaces = workspaces;
        this.internalPort = internalPort;
    }

    /**
     * @param request a request to Epi itself, whose port is the one that the person's browser can reach
     * @return where the browser gets its cookie, and then the app
     */
    static String link(HttpServletRequest request, String workspace, int port, String code) {
        return request.getScheme() + "://" + port + "-" + workspace + DOMAIN + ":" + request.getServerPort()
                + OPEN + "?code=" + code;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getServerName() == null ? "" : request.getServerName().toLowerCase(Locale.ROOT);
        if (!host.endsWith(DOMAIN) || internalPort.received(request)) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            return; // or Epi's error page would follow the half of an answer that an app gave
        }
        Matcher address = NAME.matcher(host.substring(0, host.length() - DOMAIN.length()));
        if (!address.matches()) {
            say(response, 404, "There is nothing here.");
            return;
        }
        int port = Integer.parseInt(address.group(1));
        String workspace = address.group(2);
        if (request.getRequestURI().equals(OPEN)) {
            open(request, response, workspace, port);
        } else if (cookies(request).noneMatch(cookie -> isOurs(cookie)
                && previews.isAllowed(cookie.substring(COOKIE.length() + 1), workspace, port))) {
            say(response, 401, "This preview is private. Open it from the workspace's page in Epi, or with: epi preview "
                    + workspace + " " + port);
        } else {
            forward(request, response, workspace, port);
        }
    }

    private void open(HttpServletRequest request, HttpServletResponse response, String workspace, int port)
            throws IOException {
        Matcher code = CODE.matcher(request.getQueryString() == null ? "" : request.getQueryString());
        String cookie = request.getMethod().equals("GET") && code.matches()
                ? previews.redeem(code.group(1), workspace, port).orElse(null) : null;
        if (cookie == null) {
            say(response, 401, "This link was used already or is too old. Open the preview from Epi again.");
            return;
        }
        // "Lax", because with "Strict" the browser would not send it right after a click in Epi.
        response.addHeader("Set-Cookie", COOKIE + "=" + cookie + "; Path=/; HttpOnly; SameSite=Lax; Max-Age="
                + Previews.lifetime().toSeconds());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Location", "/");
        response.setStatus(HttpServletResponse.SC_SEE_OTHER);
    }

    private void forward(HttpServletRequest request, HttpServletResponse response, String workspace, int port)
            throws IOException {
        RunService.Machine machine;
        PreviewConnection app;
        try {
            machine = workspaces.machine(workspace);
            app = previews.connect(machine, port);
        } catch (BadRequestException e) {
            say(response, 503, "The workspace " + workspace + " is not running. Start it in Epi, then reload this page.");
            return;
        } catch (RunnerException e) {
            log.debug("No preview of {}", workspace, e);
            say(response, 502, "The workspace " + workspace + " can't be reached.");
            return;
        }
        machine.session().used();
        boolean done = false;
        boolean handedOver = false;
        try {
            send(request, app);
            PreviewConnection.Head head = app.readHead();
            copyHead(head, response);
            if (head.status() == HttpServletResponse.SC_SWITCHING_PROTOCOLS) {
                response.setHeader("Connection", "Upgrade");
                response.setHeader("Upgrade", "websocket");
                request.upgrade(PreviewSocket.class).setApp(app);
                handedOver = true;
                return;
            }
            boolean hasBody = !request.getMethod().equals("HEAD") && head.status() != 204 && head.status() != 304;
            if (hasBody) {
                app.copyBody(head, response.getOutputStream());
            }
            response.flushBuffer(); // also an empty answer, which would get an error page otherwise
            done = !"close".equalsIgnoreCase(head.value("Connection"));
        } catch (ClientAbortException e) {
            throw e; // the browser left, as when a person closes the page. Tomcat knows what to do
        } catch (IOException | ServletException e) {
            log.debug("A preview of {} broke off", workspace, e);
            if (response.isCommitted()) {
                throw new CloseNowException("The browser must notice that something is missing", e);
            }
            response.reset();
            say(response, 502, "The app in the workspace " + workspace + " gave no answer.");
        } finally {
            if (done) {
                previews.release(machine, port, app);
            } else if (!handedOver) {
                app.close();
            }
        }
    }

    private static void send(HttpServletRequest request, PreviewConnection app) throws IOException {
        var head = new StringBuilder(request.getMethod()).append(' ').append(request.getRequestURI());
        if (request.getQueryString() != null) {
            head.append('?').append(request.getQueryString());
        }
        head.append(" HTTP/1.1\r\n");
        for (String name : Collections.list(request.getHeaderNames())) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_BY_HOP.contains(lower) && !lower.equals("cookie")) {
                Collections.list(request.getHeaders(name)).forEach(value -> append(head, name, value));
            }
        }
        // The app has no use for what lets the browser in here.
        String cookies = cookies(request).filter(cookie -> !isOurs(cookie)).collect(Collectors.joining("; "));
        if (!cookies.isEmpty()) {
            append(head, "Cookie", cookies);
        }
        if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
            append(head, "Connection", "Upgrade");
            append(head, "Upgrade", "websocket");
        }
        long length = request.getContentLengthLong();
        boolean chunked = length < 0 && request.getHeader("Transfer-Encoding") != null;
        if (length >= 0) {
            append(head, "Content-Length", String.valueOf(length));
        } else if (chunked) {
            append(head, "Transfer-Encoding", "chunked");
        }
        app.send(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        if (chunked) {
            app.sendChunked(request.getInputStream());
        } else {
            app.send(request.getInputStream(), length);
        }
    }

    private static void append(StringBuilder head, String name, String value) {
        head.append(name).append(": ").append(value).append("\r\n");
    }

    private static void copyHead(PreviewConnection.Head head, HttpServletResponse response) throws IOException {
        response.setStatus(head.status());
        for (PreviewConnection.Header header : head.headers()) {
            String name = header.name().toLowerCase(Locale.ROOT);
            if (name.equals("content-length")) {
                try {
                    response.setContentLengthLong(Long.parseLong(header.value()));
                } catch (NumberFormatException e) {
                    throw new IOException("This is not a length", e);
                }
            } else if (!HOP_BY_HOP.contains(name) && !(name.equals("set-cookie") && isOurs(header.value()))) {
                response.addHeader(header.name(), header.value());
            }
        }
    }

    private static java.util.stream.Stream<String> cookies(HttpServletRequest request) {
        return Collections.list(request.getHeaders("Cookie")).stream()
                .flatMap(line -> Arrays.stream(line.split(";"))).map(String::strip).filter(cookie -> !cookie.isEmpty());
    }

    private static boolean isOurs(String cookie) {
        return cookie.startsWith(COOKIE + "=");
    }

    /** Epi's own answers, as plain text. */
    private static void say(HttpServletResponse response, int status, String text) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.getOutputStream().write((text + "\n").getBytes(StandardCharsets.UTF_8));
    }
}
