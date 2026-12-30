package dev.epi.controlplane;

import dev.epi.controlplane.PrebuildStore.Prebuild;
import dev.epi.controlplane.PrebuildStore.State;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps a project folder ready for new workspaces, for each configuration that asks for it: cloned, and with its
 * hooks carried out. Which files the hooks read can't be known, so any new commit makes a folder outdated. What they
 * download can't be known either, so each is also renewed after a while. A workspace never starts from an outdated one.
 */
@Component
class Prebuilds {

    private static final Logger log = LoggerFactory.getLogger(Prebuilds.class);
    /** The same commit can work later, such as when a server was down. */
    private static final Duration RETRY = Duration.ofHours(1);
    /** Nothing was started, for example because an approval or a secret is missing, so trying costs little. */
    private static final Duration RETRY_START = Duration.ofMinutes(5);

    private record Wanted(String name, String url, String branch, String runner, long idleSeconds, boolean root, String model,
            List<String> skills, List<String> tools) {

        MachineSettings settings() {
            return new MachineSettings(url, branch, runner, idleSeconds, root, model, skills, tools);
        }
    }

    private final PrebuildStore store;
    private final Workspaces workspaces;
    private final RunService runs;
    private final RunStore runStore;
    private final GitServer git;
    private final JdbcClient db;
    /** Early enough that the next one is ready before the last one is too old. */
    private final Duration renewAfter;
    private final ReentrantLock looking = new ReentrantLock();

    /** @param onlyBackend a parameter so that it is certain to hold, as in {@link Cleanup} */
    Prebuilds(PrebuildStore store, Workspaces workspaces, RunService runs, RunStore runStore, GitServer git, JdbcClient db,
            @Value("${epi.prebuilds.max-age}") Duration maxAge, SingleInstance onlyBackend) {
        this.store = store;
        this.workspaces = workspaces;
        this.runs = runs;
        this.runStore = runStore;
        this.git = git;
        this.db = db;
        this.renewAfter = maxAge.multipliedBy(3).dividedBy(4);
    }

    @EventListener(ContextRefreshedEvent.class)
    void afterStart() throws IOException {
        store.cleanUp();
    }

    /** At a fixed rate, which has a thread of its own, because a slow server must not hold up cleaning up. */
    @Scheduled(fixedRateString = "${epi.prebuilds.interval}", initialDelayString = "${epi.prebuilds.interval}")
    void look() {
        if (!looking.tryLock()) {
            return;
        }
        try {
            wanted("where prebuild").forEach(this::look);
        } finally {
            looking.unlock();
        }
    }

    private List<Wanted> wanted(String where, Object... values) {
        return db.sql("select name, url, branch, runner, idle_seconds, root, model, skills, tools from configurations " + where)
                .params(values).query(Wanted.class).list();
    }

    private void look(Wanted configuration) {
        MachineSettings settings = configuration.settings();
        String commit = null;
        try {
            List<Prebuild> before = store.of(configuration.name());
            if (before.stream().anyMatch(each -> each.state() == State.BUILDING)) {
                return;
            }
            String newest = commit = git.newestCommit(settings.url(), settings.branch(), null);
            if (before.stream().anyMatch(each -> each.isFrom(settings, newest) && !isDue(each))) {
                return;
            }
            build(configuration);
        } catch (UnreachableException e) {
            log.debug("The repository of {} can't be reached now", configuration.name(), e);
        } catch (IOException | RuntimeException e) {
            log.warn("No folder could be prebuilt for {}", configuration.name(), e);
            store.failed(configuration.name(), settings, commit, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** Whether another one should be made from the same commit. */
    private boolean isDue(Prebuild before) {
        return switch (before.state()) {
            case BUILDING -> false;
            case READY -> !before.isYoungerThan(renewAfter);
            case FAILED -> !before.isYoungerThan(before.runId() == null ? RETRY_START : RETRY);
            case EXPIRED -> true;
        };
    }

    private Run build(Wanted configuration) throws IOException {
        UUID id = UUID.randomUUID();
        MachineSettings settings = configuration.settings();
        store.forgetFailed(configuration.name());
        try {
            Run run = workspaces.prebuild(settings, commit -> store.begin(id, configuration.name(), settings, commit),
                    folder -> store.keep(id, folder));
            store.setRun(id, run.id());
            runStore.setCause(run.id(), "configuration " + configuration.name());
            return run;
        } catch (IOException | RuntimeException e) {
            store.delete(id);
            throw e;
        }
    }

    /** Makes a new one because a person says so, whatever there is. */
    Run build(String name) throws IOException {
        looking.lock();
        try {
            Wanted configuration = wanted("where name = ? and prebuild", name).stream().findFirst().orElseThrow(() ->
                    new BadRequestException("The configuration '" + name + "' has no prebuilt workspaces. Turn them on first"));
            if (store.of(name).stream().anyMatch(each -> each.state() == State.BUILDING)) {
                throw new BadRequestException("It is being built already");
            }
            return build(configuration);
        } finally {
            looking.unlock();
        }
    }

    /** Removes what no longer fits a configuration that was saved, and soon makes what is missing. */
    void changed(String name, MachineSettings settings, boolean wanted) {
        looking.lock();
        try {
            remove(name, each -> !wanted || each.state() == State.FAILED || !each.isFrom(settings));
        } finally {
            looking.unlock();
        }
        if (wanted) {
            Thread.ofVirtual().name("prebuild-" + name).start(this::look);
        }
    }

    /** For a configuration that is about to be deleted. */
    void removeAll(String name) {
        looking.lock();
        try {
            remove(name, each -> true);
        } finally {
            looking.unlock();
        }
    }

    private void remove(String name, Predicate<Prebuild> which) {
        store.of(name).stream().filter(which).forEach(each -> {
            store.delete(each.id());
            if (each.state() == State.BUILDING && each.runId() != null) {
                runs.cancel(each.runId());
            }
        });
    }
}
