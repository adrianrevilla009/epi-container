package dev.epi.controlplane;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/** What Epi consists of, and how to find out whether each part works. */
@Component
class HealthParts {

    interface Attempt {
        /** Fails with a message for a person if the part does not work. */
        void run() throws Exception;
    }

    /** @param effect what does not work without it, as a sentence */
    record Part(String name, String title, String effect, Attempt attempt) {}

    private static final int TIMEOUT_MILLIS = 5000;
    /** No run has it, so the gateway refuses it. That it does so shows that everything on the way works. */
    private static final String NO_TOKEN = "health";
    /** So many failures in a row are hardly the fault of one project. */
    private static final int STARTS = 3;
    private static final int ANSWERS = 5;

    private final JdbcClient db;
    private final Path disk;
    private final DataSize minFreeDisk;
    private final List<Part> all = new ArrayList<>();

    HealthParts(JdbcClient db, RunService runs, EpiProperties properties,
            @Value("${epi.health.min-free-disk}") DataSize minFreeDisk,
            @Value("${epi.health.obfuscator-address}") String obfuscator) {
        this.db = db;
        this.disk = properties.savedDirectory().toAbsolutePath();
        this.minFreeDisk = minFreeDisk;
        all.add(new Part("database", "Database", "Without it, Epi can't do anything.",
                () -> db.sql("select 1").query(Integer.class).single()));
        runs.runners().forEach((name, runner) -> all.add(new Part("runner-" + name,
                name.equals("local") ? "Docker" : name.equals("aws") ? "AWS" : name,
                "Without it, no run or workspace can start there.", runner::list)));
        EpiProperties.Gateway gateway = properties.gateway();
        if (gateway.enabled()) {
            String proxy = fromHere(gateway.proxyAddress(), gateway.proxyContainer());
            String ai = fromHere(gateway.aiAddress(), gateway.aiContainer());
            all.add(new Part("proxy", "Network proxy",
                    "Without it, runs and workspaces reach none of their hosts.", () -> tryProxy(proxy)));
            all.add(new Part("ai", "AI route", "Without it, AI programs don't work.",
                    () -> expect(ask(ai, "GET /v1/models HTTP/1.1\r\nHost: epi\r\nAuthorization: Bearer " + NO_TOKEN),
                            "may not make this AI request")));
            all.add(new Part("obfuscator", "Hiding of secrets and personal data",
                    "Without it, no AI request goes out.",
                    () -> expect(ask(obfuscator, "GET / HTTP/1.1\r\nHost: epi"), "did not come through the gateway")));
            all.add(new Part("answers", "Answers of the AI", "AI programs will probably get no answer now.", this::tryAnswers));
        }
        all.add(new Part("disk", "Disk space", "When the disk is full, nothing can be saved or built.", this::tryDisk));
        all.add(new Part("starts", "Starts of runs and workspaces", "New ones will probably fail too.", this::tryStarts));
    }

    List<Part> all() {
        return all;
    }

    /**
     * The name in an address is only known in the networks of the runs. The backend is in another one, where Docker knows
     * the container's own name.
     */
    private static String fromHere(String address, String container) {
        return address.startsWith(":") ? TaskAddress.complete(address) : container + address.substring(address.lastIndexOf(':'));
    }

    private static void tryProxy(String address) throws IOException {
        String login = Base64.getEncoder().encodeToString(("epi:" + NO_TOKEN).getBytes(StandardCharsets.US_ASCII));
        String answer = ask(address, "GET http://health.invalid/ HTTP/1.1\r\nHost: health.invalid\r\nProxy-Authorization: Basic " + login);
        if (answer.contains("the Epi backend is not available")) {
            throw new IOException("It can't reach the backend");
        }
        expect(answer, "token is not valid");
    }

    private static void expect(String answer, String text) throws IOException {
        if (!answer.contains(text)) {
            throw new IOException("It gives an unexpected answer: " + answer.lines().findFirst().orElse("nothing"));
        }
    }

    /** By hand, because Java's own client can't talk to a proxy like this. */
    private static String ask(String address, String request) throws IOException {
        int colon = address.lastIndexOf(':');
        try (var socket = new Socket()) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            socket.connect(new InetSocketAddress(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1))),
                    TIMEOUT_MILLIS);
            socket.getOutputStream().write((request + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readNBytes(10_000), StandardCharsets.UTF_8);
        } catch (UnknownHostException e) {
            throw new IOException("It is not running");
        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("It does not answer");
        } catch (IOException e) {
            throw new IOException("It can't be reached: " + e.getMessage(), e);
        }
    }

    private void tryDisk() throws IOException {
        Path existing = disk;
        while (Files.notExists(existing)) {
            existing = existing.getParent();
        }
        long free = Files.getFileStore(existing).getUsableSpace();
        if (free < minFreeDisk.toBytes()) {
            throw new IOException("Only %.1f GB are free".formatted(free / 1073741824.0));
        }
    }

    /** Nothing is asked for this, because it would cost money. It looks at what programs asked just now. */
    private void tryAnswers() throws IOException {
        record Asked(boolean failed, String error) {}
        List<Asked> newest = db.sql("""
                select failed_by is not null as failed, error from ai_requests
                 where at > now() - interval '15 minutes' and message and (failed_by is null or failed_by = 'PROVIDER')
                   and status not in (400, 404, 413, 422) -- the program asked for something wrong
                 order by at desc limit ?
                """).param(ANSWERS).query(Asked.class).list();
        if (newest.size() == ANSWERS && newest.stream().allMatch(Asked::failed)) {
            throw new IOException("The last " + ANSWERS + " AI requests failed. The newest: " + newest.getFirst().error());
        }
    }

    private void tryStarts() throws IOException {
        record End(boolean failed, String reason) {}
        List<End> newest = db.sql("""
                select outcome = 'FAILED' and not exists (
                           select from run_events where run_id = runs.id and to_state = 'RUNNING') as failed, reason
                  from runs
                 where finished_at > now() - interval '1 day' and outcome <> 'CANCELLED'
                 order by finished_at desc limit ?
                """).param(STARTS).query(End.class).list();
        if (newest.size() == STARTS && newest.stream().allMatch(End::failed)) {
            throw new IOException("The last " + STARTS + " could not start. The newest: " + newest.getFirst().reason());
        }
    }
}
