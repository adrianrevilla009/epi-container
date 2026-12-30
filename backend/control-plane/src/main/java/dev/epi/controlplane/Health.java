package dev.epi.controlplane;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Tries each part of Epi every now and then, remembers when one did not work, and raises an alert.
 * What it knows about the present is in memory, so that it can also tell that the database is gone.
 */
@Component
class Health {

    private static final Logger log = LoggerFactory.getLogger(Health.class);

    private static final String DATABASE = "database";
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    /** One failed attempt can be chance. */
    private static final int ATTEMPTS = 2;

    /**
     * How a part was when it was last tried.
     *
     * @param effect what does not work without it
     * @param problem null if it works
     * @param since when the problem began, or null
     */
    record Status(String name, String title, String effect, String problem, Instant since, long milliseconds) {}

    /** @param checkedAt null if nothing was tried yet */
    record Report(boolean ok, Instant checkedAt, List<Status> parts) {}

    /** What went wrong with a part, until it is written down that this is over. */
    private static final class Trouble {
        private final Instant since;
        private String problem;
        private int times;
        private boolean told;

        private Trouble(Instant since) {
            this.since = since;
        }
    }

    private final Collection<HealthParts.Part> parts;
    private final OutageStore outages;
    private final Alerts alerts;
    private final Duration interval;
    private final Duration patience;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, CompletableFuture<Void>> attempts = new LinkedHashMap<>();
    private final Map<String, Trouble> troubles = new LinkedHashMap<>();
    private Instant lastLook;
    private volatile Report report = new Report(true, null, List.of());

    @Autowired
    Health(HealthParts parts, OutageStore outages, Alerts alerts, @Value("${epi.health.interval}") Duration interval) {
        this(parts.all(), outages, alerts, interval, PATIENCE);
    }

    Health(Collection<HealthParts.Part> parts, OutageStore outages, Alerts alerts, Duration interval, Duration patience) {
        this.parts = parts;
        this.outages = outages;
        this.alerts = alerts;
        this.interval = interval;
        this.patience = patience;
    }

    Report report() {
        return report;
    }

    @Scheduled(fixedDelayString = "${epi.health.interval}", initialDelayString = "${epi.health.first-look}")
    synchronized void look() {
        Instant now = Instant.now();
        List<Status> found = tryAll(now);
        boolean ok = found.stream().allMatch(part -> part.problem() == null);
        report = new Report(ok, now, found);
        if (found.stream().noneMatch(part -> part.name().equals(DATABASE) && part.problem() != null)) {
            try {
                writeDown(now, found);
            } catch (RuntimeException e) {
                log.warn("Could not store how Epi's parts are; it will be tried again", e);
            }
        }
        lastLook = now;
    }

    /** All at the same time, so that one that hangs does not hold up the others. */
    private List<Status> tryAll(Instant now) {
        for (HealthParts.Part part : parts) {
            CompletableFuture<Void> last = attempts.get(part.name());
            if (last == null || last.isDone()) { // one that still hangs is not tried a second time beside it
                attempts.put(part.name(), CompletableFuture.runAsync(() -> {
                    try {
                        part.attempt().run();
                    } catch (Exception e) {
                        throw new java.util.concurrent.CompletionException(e);
                    }
                }, threads));
            }
        }
        long start = System.nanoTime();
        List<Status> found = new ArrayList<>();
        Map<String, Long> times = new java.util.concurrent.ConcurrentHashMap<>();
        attempts.forEach((name, attempt) -> attempt.whenComplete((nothing, e) -> times.put(name, System.nanoTime() - start)));
        for (HealthParts.Part part : parts) {
            String problem = problem(attempts.get(part.name()), start);
            long time = times.getOrDefault(part.name(), System.nanoTime() - start);
            if (problem == null) {
                found.add(new Status(part.name(), part.title(), part.effect(), null, null, time / 1_000_000));
                continue;
            }
            Trouble trouble = troubles.computeIfAbsent(part.name(), name -> new Trouble(now));
            trouble.problem = problem;
            trouble.times++;
            if (trouble.times == ATTEMPTS) {
                log.warn("A problem with a part of Epi: {}: {}", part.title(), problem);
            }
            found.add(new Status(part.name(), part.title(), part.effect(), problem, trouble.since, time / 1_000_000));
        }
        return found;
    }

    private String problem(CompletableFuture<Void> attempt, long start) {
        try {
            attempt.get(Math.max(1, patience.toNanos() - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
            return null;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String text = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage().strip();
            return text.length() > 500 ? text.substring(0, 500) + "…" : text;
        } catch (TimeoutException e) {
            return "It does not answer";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Epi is stopping";
        }
    }

    private void writeDown(Instant now, List<Status> found) {
        // Also after this computer slept: nothing was looked at in that time.
        outages.lookedAt(now, lastLook, interval.multipliedBy(3).plus(patience));
        for (Status part : found) {
            Trouble trouble = troubles.get(part.name());
            if (trouble == null) {
                continue;
            }
            String scope = "health " + part.name();
            if (part.problem() != null) {
                if (trouble.times >= ATTEMPTS && !trouble.told) {
                    outages.begin(part.name(), trouble.since, trouble.problem);
                    alerts.raise(scope, "Epi has a problem: " + part.title() + ". " + sentence(trouble.problem) + " " + part.effect());
                    trouble.told = true;
                }
                continue;
            }
            if (trouble.told) {
                outages.end(part.name(), now);
                alerts.settle(scope);
                alerts.mention(scope, "Epi: the problem is over: " + part.title() + ". It lasted " + describe(trouble.since, now) + ".");
            } else if (trouble.times >= ATTEMPTS) { // the database, which could not store its own outage
                outages.begin(part.name(), trouble.since, trouble.problem);
                outages.end(part.name(), now);
                alerts.raise(scope, "Epi had a problem that is over: " + part.title() + ". " + sentence(trouble.problem)
                        + " It lasted " + describe(trouble.since, now) + ".");
            }
            troubles.remove(part.name());
        }
    }

    private static String sentence(String text) {
        return text.matches("(?s).*[.!?…]") ? text : text + ".";
    }

    private static String describe(Instant from, Instant to) {
        Duration time = Duration.between(from, to);
        return time.toMinutes() < 1 ? "less than a minute"
                : time.toMinutes() < 120 ? time.toMinutes() + " min" : time.toHours() + " h";
    }
}
