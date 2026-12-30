package dev.epi.controlplane;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a person should know although they are not looking. An alert shows in the app, and goes to a web address
 * of the person's choice if there is one. {@link Budgets} sends the new ones every now and then.
 */
@Component
class Alerts {

    private static final Logger log = LoggerFactory.getLogger(Alerts.class);

    /** The secret with the address that alerts are sent to. It is one, because who knows it can write there. */
    static final String WEBHOOK = "EPI_ALERT_WEBHOOK";

    /** @param percent how much of a budget is used; null if it is not about a budget */
    record Alert(long id, Integer percent, String text, Instant at, boolean seen, Instant sentAt, String problem) {}

    private final JdbcClient db;
    private final Secrets secrets;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = new JsonMapper();

    Alerts(JdbcClient db, Secrets secrets) {
        this.db = db;
        this.secrets = secrets;
    }

    /** For anything but budgets. Says nothing if the person has the same alert in front of them. */
    void raise(String scope, String text) {
        db.sql("""
                insert into alerts (scope, text) select :scope, :text
                 where not exists (select from alerts where scope = :scope and text = :text and not seen)
                """).param("scope", scope).param("text", text).update();
    }

    /** Only for the web address: in the app, good news would be one more thing to click away. */
    void mention(String scope, String text) {
        db.sql("insert into alerts (scope, text, seen) values (?, ?, true)").params(scope, text).update();
    }

    /** What was said about it is no longer true. */
    void settle(String scope) {
        db.sql("update alerts set seen = true where scope = ?").param(scope).update();
    }

    /** What could not be sent is tried again for a day. */
    void send() {
        String address = secrets.find(WEBHOOK, null).orElse(null);
        if (address == null) {
            return;
        }
        for (Alert alert : db.sql("select * from alerts where sent_at is null and at > now() - interval '1 day' order by id")
                .query(Alert.class).list()) {
            try {
                post(address, alert.text());
                db.sql("update alerts set sent_at = now(), problem = null where id = ?").param(alert.id()).update();
            } catch (BadRequestException e) {
                log.warn("An alert could not be sent: {}", e.getMessage());
                db.sql("update alerts set problem = ? where id = ?").params(e.getMessage(), alert.id()).update();
            }
        }
    }

    void sendTest() {
        post(secrets.find(WEBHOOK, null).orElseThrow(() -> new BadRequestException(
                "There is no address to send alerts to. Add it as the secret " + WEBHOOK)), "Epi: this is a test. Alerts arrive here.");
    }

    /** In the form that Slack, Mattermost, Google Chat and others take. The address is never in a message. */
    private void post(String address, String text) {
        try {
            var request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("text", text)))).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 300) {
                throw new BadRequestException("The address in " + WEBHOOK + " answered with status " + status);
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("The secret " + WEBHOOK + " is not a web address");
        } catch (IOException e) {
            throw new BadRequestException("The address in " + WEBHOOK + " does not answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BadRequestException("Epi is stopping");
        }
    }

    List<Alert> all() {
        return db.sql("select * from alerts order by id desc limit 20").query(Alert.class).list();
    }

    /** @param newest what the person saw; one that came in the meantime stays new */
    void markSeen(long newest) {
        db.sql("update alerts set seen = true where id <= ?").param(newest).update();
    }
}
