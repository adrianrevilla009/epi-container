package dev.epi.controlplane;

import dev.epi.controlplane.Trigger.Event;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starts workflows at a time, or for a new issue or pull request. Nobody is there to approve anything then, so a
 * run starts only with what was approved before, and only for people who belong to the repository.
 */
@Component
class Triggers {

    private static final Logger log = LoggerFactory.getLogger(Triggers.class);
    private static final JsonMapper JSON = new JsonMapper();
    private static final Pattern VALUE = Pattern.compile("\\{([A-Za-z_]+)}");
    /** GitHub allows 60 requests in an hour without a token. */
    private static final int SLOWER_WITHOUT_TOKEN = 5;

    private final TriggerStore store;
    private final RunStore runStore;
    private final Projects projects;
    private final GitHub gitHub;
    private final Alerts alerts;
    private final Duration gitHubInterval;
    private final int maxPerDay;
    private final ReentrantLock looking = new ReentrantLock();
    /** What GitHub answered last, for each trigger that has dealt with all of it. */
    private final Map<UUID, String> etags = new ConcurrentHashMap<>();

    /** @param onlyBackend a parameter so that it is certain to hold, as in {@link Cleanup} */
    Triggers(TriggerStore store, RunStore runStore, Projects projects, GitHub gitHub, Alerts alerts,
            @Value("${epi.triggers.github-interval}") Duration gitHubInterval,
            @Value("${epi.triggers.max-per-day}") int maxPerDay, SingleInstance onlyBackend) {
        this.store = store;
        this.runStore = runStore;
        this.projects = projects;
        this.gitHub = gitHub;
        this.alerts = alerts;
        this.gitHubInterval = gitHubInterval;
        this.maxPerDay = maxPerDay;
    }

    /** What a person decides about a trigger. Null means the default. */
    record Settings(Event event, String url, String branch, String workflow, String runner, Map<String, String> inputs,
            String schedule, String zone, String label) {}

    /** @param newest what it started or did not start, the newest first */
    record View(String name, Event event, String url, String branch, String workflow, String runner, Map<String, String> inputs,
            String schedule, String zone, String label, boolean paused, Instant nextAt, String problem,
            List<TriggerStore.Item> newest) {}

    List<View> all() {
        return store.all().stream().map(each -> new View(each.name(), each.event(), each.url(), each.branch(), each.workflow(),
                each.runner(), inputs(each), each.schedule(), each.zone(), each.label(), each.paused(), each.nextAt(),
                each.problem(), store.newest(each.id()))).toList();
    }

    /** Adds or replaces it, if its workflow could start now. */
    void save(String name, Settings settings) throws IOException {
        Trigger trigger = checked(name, settings);
        String commit = projects.newestCommit(trigger.url(), trigger.branch());
        projects.check(trigger.url(), commit, trigger.workflow(), trigger.runner(), inputs(trigger));
        Trigger before = store.find(name).orElse(null);
        boolean sameList = before != null && before.event() == trigger.event() && before.url().equals(trigger.url())
                && before.branch().equals(trigger.branch()) && before.label().equals(trigger.label());
        store.save(trigger, sameList ? null : whatIsThere(trigger));
        if (before != null) {
            etags.remove(before.id());
        }
        alerts.settle(scope(name));
    }

    private Trigger checked(String name, Settings settings) {
        MachineSettings.checkedName(name);
        Event event = settings.event();
        if (event == null || settings.url() == null || settings.workflow() == null) {
            throw new BadRequestException("event, url and workflow are required");
        }
        String url = GitServer.checked(settings.url());
        String schedule = text(settings.schedule());
        String zone = text(settings.zone());
        String label = text(settings.label());
        Instant nextAt = Instant.now();
        if (event == Event.SCHEDULE) {
            zone = zone.isEmpty() ? "UTC" : zone;
            nextAt = next(schedule, zone);
            if (!label.isEmpty()) {
                throw new BadRequestException("A label is for issues and pull requests, not for a schedule");
            }
        } else if (!schedule.isEmpty() || !zone.isEmpty()) {
            throw new BadRequestException("A schedule or a time zone is not for issues and pull requests");
        }
        Map<String, String> inputs = settings.inputs() == null ? Map.of() : settings.inputs();
        Set<String> names = GitHub.valueNames(event);
        inputs.forEach((input, value) -> VALUE.matcher(value).results().map(found -> found.group(1))
                .filter(found -> !names.contains(found)).findFirst().ifPresent(found -> {
                    throw new BadRequestException("The input '" + input + "' has {" + found + "}, which "
                            + (names.isEmpty() ? "a schedule does not have" : "is not one of "
                                    + names.stream().sorted().map(each -> "{" + each + "}").collect(Collectors.joining(", "))));
                }));
        return new Trigger(null, name, event, url, text(settings.branch()), settings.workflow().strip(),
                settings.runner() == null ? "local" : settings.runner(), JSON.writeValueAsString(new TreeMap<>(inputs)), schedule,
                zone, label, false, nextAt, null);
    }

    private static String text(String given) {
        return given == null ? "" : given.strip();
    }

    /** @param schedule five fields as in cron, or a word such as {@code @daily} */
    static Instant next(String schedule, String zone) {
        boolean word = schedule.startsWith("@");
        if (!word && schedule.split("\\s+").length != 5) {
            throw new BadRequestException("A schedule has five parts: minute, hour, day, month and weekday."
                    + " '0 9 * * 1-5' is 9:00 from Monday to Friday");
        }
        try {
            ZonedDateTime next = CronExpression.parse(word ? schedule : "0 " + schedule).next(ZonedDateTime.now(ZoneId.of(zone)));
            if (next == null) {
                throw new BadRequestException("The schedule '" + schedule + "' never comes");
            }
            return next.toInstant();
        } catch (DateTimeException e) {
            throw new BadRequestException("There is no time zone '" + zone + "'. One looks like Europe/Madrid");
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("The schedule '" + schedule + "' is not valid: " + e.getMessage());
        }
    }

    /** Only what comes later starts something. */
    private Collection<String> whatIsThere(Trigger trigger) {
        return trigger.event() == Event.SCHEDULE ? List.of()
                : gitHub.open(trigger.event(), trigger.url(), trigger.branch(), trigger.label(), null, item -> false)
                        .items().stream().map(GitHub.Item::key).toList();
    }

    void pause(String name) {
        store.pause(find(name).id());
    }

    void resume(String name) {
        Trigger trigger = find(name);
        if (trigger.paused()) {
            Instant next = trigger.event() == Event.SCHEDULE ? next(trigger.schedule(), trigger.zone()) : Instant.now();
            store.resume(trigger.id(), next, whatIsThere(trigger));
        }
    }

    void delete(String name) {
        Trigger trigger = find(name);
        store.delete(trigger.id());
        etags.remove(trigger.id());
        alerts.settle(scope(name));
    }

    private Trigger find(String name) {
        return store.find(name).orElseThrow(() -> new BadRequestException("There is no trigger '" + name + "'"));
    }

    /**
     * Starts it because a person says so, also for what was there before or did not start.
     *
     * @param number of the issue or pull request; null for a schedule
     */
    Run start(String name, Long number) throws IOException {
        Trigger trigger = find(name);
        if ((trigger.event() == Event.SCHEDULE) != (number == null)) {
            throw new BadRequestException(number == null ? "Say for which number it should start" : "A schedule has no numbers");
        }
        GitHub.Item item = number == null ? null : gitHub.one(trigger.event(), trigger.url(), number);
        String key = item == null ? Instant.now().toString() : item.key();
        store.claimAgain(trigger.id(), key);
        return launch(trigger, key, item);
    }

    @EventListener(ContextRefreshedEvent.class)
    void afterStart() {
        store.failInterrupted();
    }

    /** At a fixed rate, which has a thread of its own, because a slow server must not hold up cleaning up. */
    @Scheduled(fixedRateString = "${epi.triggers.interval}", initialDelayString = "${epi.triggers.interval}")
    void look() {
        if (!looking.tryLock()) {
            return;
        }
        try {
            store.due().forEach(this::look);
        } finally {
            looking.unlock();
        }
    }

    private void look(Trigger trigger) {
        String problem;
        Instant next;
        boolean temporary = false;
        try {
            if (trigger.event() == Event.SCHEDULE) {
                problem = onSchedule(trigger);
                next = next(trigger.schedule(), trigger.zone());
            } else {
                next = Instant.now().plus(gitHubInterval.multipliedBy(gitHub.hasToken(trigger.url()) ? 1 : SLOWER_WITHOUT_TOKEN));
                problem = onGitHub(trigger);
            }
        } catch (UnreachableException e) {
            problem = e.getMessage();
            next = e.retryAt();
            temporary = true;
        } catch (RuntimeException e) {
            log.warn("Trigger {} failed", trigger.name(), e);
            problem = messageOf(e);
            next = Instant.now().plus(gitHubInterval.multipliedBy(SLOWER_WITHOUT_TOKEN));
        }
        // What goes away by itself is only shown, as when a laptop has no network.
        if (problem != null && !temporary && !problem.equals(trigger.problem())) {
            alerts.raise(scope(trigger.name()), "Epi: the trigger " + trigger.name() + " has a problem. " + problem);
        }
        store.setNext(trigger, next, problem);
    }

    /** One that was missed because Epi was off starts late, but only once. */
    private String onSchedule(Trigger trigger) {
        String key = trigger.nextAt().truncatedTo(ChronoUnit.SECONDS).toString();
        if (store.hasUnfinishedRun(trigger.id())) {
            store.skipped(trigger.id(), key, "The run before it was not over");
            return null;
        }
        if (store.startsToday(trigger.id()) >= maxPerDay) {
            return tooMany();
        }
        return startOnce(trigger, key, null);
    }

    private String onGitHub(Trigger trigger) {
        GitHub.Answer answer = gitHub.open(trigger.event(), trigger.url(), trigger.branch(), trigger.label(),
                etags.get(trigger.id()), item -> store.isKnown(trigger.id(), item.key()));
        String problem = null;
        for (GitHub.Item item : answer.items().stream().sorted(Comparator.comparing(GitHub.Item::number)).toList()) {
            if (store.isKnown(trigger.id(), item.key())) {
                continue;
            }
            if (!item.trusted()) {
                store.skipped(trigger.id(), item.key(), item.author() + " does not belong to the repository");
                continue;
            }
            if (store.startsToday(trigger.id()) >= maxPerDay) {
                return tooMany(); // the rest stays new
            }
            String failed = startOnce(trigger, item.key(), item);
            problem = failed == null ? problem : failed;
        }
        if (answer.etag() != null) {
            etags.put(trigger.id(), answer.etag());
        }
        return problem;
    }

    private String tooMany() {
        return "It started " + maxPerDay + " runs within a day, which is the limit. It goes on when there is room again";
    }

    /** @return what went wrong, or null */
    private String startOnce(Trigger trigger, String key, GitHub.Item item) {
        if (!store.claim(trigger.id(), key)) {
            return null;
        }
        try {
            launch(trigger, key, item);
            return null;
        } catch (UnreachableException e) {
            store.forget(trigger.id(), key);
            throw e;
        } catch (IOException | RuntimeException e) {
            log.warn("Trigger {} could not start a run for {}", trigger.name(), key, e);
            return (item == null ? "" : "Number " + item.number() + ": ") + messageOf(e);
        }
    }

    /** Starts the run of something that was claimed. */
    private Run launch(Trigger trigger, String key, GitHub.Item item) throws IOException {
        try {
            String commit = item != null && item.commit() != null ? item.commit()
                    : projects.newestCommit(trigger.url(), trigger.branch());
            Map<String, String> inputs = inputs(trigger);
            if (item != null) {
                inputs.replaceAll((name, value) -> filled(value, item.values()));
            }
            Run run = projects.start(trigger.url(), commit, trigger.workflow(), trigger.runner(), inputs);
            store.started(trigger.id(), key, run.id());
            runStore.setCause(run.id(), "trigger " + trigger.name() + switch (trigger.event()) {
                case SCHEDULE -> "";
                case ISSUE -> ", issue " + item.number();
                case PULL_REQUEST -> ", pull request " + item.number();
            });
            return run;
        } catch (IOException | RuntimeException e) {
            store.failed(trigger.id(), key, messageOf(e));
            throw e;
        }
    }

    /** In one pass, so that a title with "{body}" in it stays as it is. */
    static String filled(String text, Map<String, String> values) {
        return VALUE.matcher(text).replaceAll(found -> Matcher.quoteReplacement(values.get(found.group(1))));
    }

    private static Map<String, String> inputs(Trigger trigger) {
        return JSON.readValue(trigger.inputs(), new TypeReference<TreeMap<String, String>>() {});
    }

    private static String scope(String name) {
        return "trigger " + name;
    }

    private static String messageOf(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
