package dev.epi.controlplane;

import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Counts and times what goes through the gateway. {@link TrafficController} shows it. */
@Component
class Traffic {

    enum By { PROVIDER, EPI, CALLER }

    /**
     * How an AI request went.
     *
     * @param model as it was asked for, or the name of one of the person's own
     * @param message whether it was one to the AI, and not a list of models or a count of tokens
     * @param failedBy null if it got a complete answer
     * @param epiMillis what Epi needed before the request went out
     * @param firstMillis from then to the first piece of the answer; null if there was none
     * @param answerMillis from then to the end of the answer; null if the request did not go out
     * @param hidden how many different values of each kind were hidden
     * @param signs how many signs of a prompt injection it had
     */
    record AiRequest(UUID run, String model, boolean own, boolean message, int status, By failedBy, String error,
            long epiMillis, Long firstMillis, Long answerMillis, long outputTokens, Map<String, Integer> hidden, int signs) {}

    /** @param error why the proxy could not open it, or null */
    record Connected(UUID run, String host, Integer millis, String error) {}

    /** Containers choose what they ask for, so without limits they could fill the database. */
    private static final int MAX_REQUESTS_A_DAY = 10_000;
    private static final int MAX_HOSTS = 1000;
    private static final String OTHERS = "(others)";

    /** The times to connect are only stored roughly. */
    static final List<Integer> STEPS = List.of(1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000, 20_000, 60_000, 600_000);

    private final JdbcClient db;
    private final JsonMapper json = new JsonMapper();

    Traffic(JdbcClient db) {
        this.db = db;
    }

    void record(AiRequest request) {
        db.sql("""
                insert into ai_requests (run_id, model, own, message, status, failed_by, error, epi_ms, first_ms, answer_ms,
                                         output_tokens, hidden, signs)
                select :run, :model, :own, :message, :status, :failedBy, :error, :epi, :first, :answer, :tokens, :hidden::jsonb, :signs
                 where exists (select from runs where id = :run)
                   and (select count(*) from ai_requests where run_id = :run and at > now() - interval '1 day') < :max
                """)
                .param("run", request.run())
                .param("model", request.model().length() > 100 ? request.model().substring(0, 100) : request.model())
                .param("own", request.own())
                .param("message", request.message())
                .param("status", request.status())
                .param("failedBy", request.failedBy() == null ? null : request.failedBy().name(), Types.VARCHAR)
                .param("error", request.error(), Types.VARCHAR)
                .param("epi", request.epiMillis())
                .param("first", request.firstMillis(), Types.BIGINT)
                .param("answer", request.answerMillis(), Types.BIGINT)
                .param("tokens", request.outputTokens())
                .param("hidden", json.writeValueAsString(request.hidden() == null ? Map.of() : request.hidden()))
                .param("signs", request.signs())
                .param("max", MAX_REQUESTS_A_DAY)
                .update();
    }

    /** An AI request that was refused before anybody read it. */
    void refusedOnTheWay(UUID run) {
        record(new AiRequest(run, "unknown", false, false, 0, By.EPI, "not_allowed", 0, null, null, 0, Map.of(), 0));
    }

    void blocked(UUID run, String host) {
        count(run, host, "BLOCKED", "", 0, Instant.now());
    }

    @Transactional
    void record(List<Connected> connections) {
        for (Connected each : connections) {
            count(each.run(), each.host(), each.error() == null ? "OPENED" : "FAILED", each.error() == null ? "" : each.error(),
                    each.millis() == null ? 0 : step(each.millis()), Instant.now());
        }
    }

    /** Longer than the longest time that can be asked for. */
    @Scheduled(fixedDelayString = "PT6H", initialDelayString = "PT10M")
    void forgetOld() {
        db.sql("delete from ai_requests where at < now() - interval '92 days'").update();
        db.sql("delete from connections where hour < now() - interval '92 days'").update();
    }

    private static int step(int millis) {
        return STEPS.stream().filter(step -> millis <= step).findFirst().orElse(STEPS.getLast());
    }

    private void count(UUID run, String name, String outcome, String error, int upTo, Instant at) {
        db.sql("""
                insert into connections (hour, run_id, host, outcome, error, up_to_ms, times)
                select date_trunc('hour', :at::timestamptz), :run,
                       case when exists (select from connections where run_id = :run and host = :host)
                              or (select count(distinct host) from connections where run_id = :run) < :max
                            then :host else :others end,
                       :outcome, :error, :upTo, 1
                 where exists (select from runs where id = :run)
                on conflict (hour, run_id, host, outcome, error, up_to_ms) do update set times = connections.times + 1
                """)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("run", run)
                .param("host", name.length() > 300 ? name.substring(0, 300) : name)
                .param("max", MAX_HOSTS)
                .param("others", OTHERS)
                .param("outcome", outcome)
                .param("error", error)
                .param("upTo", upTo)
                .update();
    }
}
