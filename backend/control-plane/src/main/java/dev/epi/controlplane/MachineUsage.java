package dev.epi.controlplane;

import dev.epi.runner.Consumption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Asks every container how much of its CPU, memory and disk it uses, and warns before one is full.
 * Project code can interfere with the answers, so nothing is decided by them.
 */
@Component
class MachineUsage {

    private static final Logger log = LoggerFactory.getLogger(MachineUsage.class);

    private static final double FULL = 0.9;
    /** Below this it is no longer nearly full. The space between keeps it from coming and going. */
    private static final double ENOUGH = 0.8;
    /** A build may need much for a moment. */
    private static final int TIMES = 3;

    private final RunService runs;
    private final RunStore store;
    private final Alerts alerts;
    private final JdbcClient db;
    private final Map<UUID, Machine> machines = new ConcurrentHashMap<>();

    MachineUsage(RunService runs, RunStore store, Alerts alerts, JdbcClient db) {
        this.runs = runs;
        this.store = store;
        this.alerts = alerts;
        this.db = db;
    }

    /** What is known about the container of a run from the times before. */
    static final class Machine {
        private final String container;
        private Instant at;
        private Consumption before;
        private int timesFull;
        private boolean memorySaid;
        private boolean diskSaid;

        Machine(String container) {
            this.container = container;
        }
    }

    @Scheduled(fixedDelayString = "${epi.usage-interval}", initialDelayString = "${epi.usage-interval}")
    void look() {
        var running = runs.withContainer();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (RunService.Container each : running) {
                threads.submit(() -> look(each));
            }
        }
        forget(running.stream().map(RunService.Container::run).collect(Collectors.toSet()));
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
    void forgetOld() {
        db.sql("delete from machine_usage where at < now() - interval '7 days'").update();
    }

    private void forget(Set<UUID> running) {
        for (UUID run : Set.copyOf(machines.keySet())) {
            if (!running.contains(run)) {
                machines.remove(run);
                alerts.settle("memory:" + run);
                alerts.settle("disk:" + run);
            }
        }
    }

    private void look(RunService.Container each) {
        try {
            Consumption now = each.runner().consumption(each.id());
            record(each.run(), each.id(), each.runner().hasOwnDisks(), now, Instant.now());
        } catch (RuntimeException e) {
            // It may just have ended, or be from before this existed.
            log.debug("Run {} did not say what it uses", each.run(), e);
        }
    }

    void record(UUID run, String container, boolean ownDisk, Consumption now, Instant at) {
        Machine machine = machines.compute(run, (id, known) ->
                known == null || !known.container.equals(container) ? new Machine(container) : known);
        Double cpu = null;
        if (machine.before != null && now.cpuMillis() >= machine.before.cpuMillis()) {
            long passed = Math.max(1, Duration.between(machine.at, at).toMillis());
            cpu = Math.min(1024, (double) (now.cpuMillis() - machine.before.cpuMillis()) / passed);
        }
        db.sql("""
                insert into machine_usage (run_id, at, cpu, memory_bytes, memory_limit_bytes, disk_bytes, disk_total_bytes, own_disk)
                select :run, :at, :cpu, :memory, :limit, :disk, :total, :own where exists (select from runs where id = :run)
                on conflict do nothing
                """)
                .param("run", run).param("at", at.atOffset(ZoneOffset.UTC)).param("cpu", cpu, java.sql.Types.DOUBLE)
                .param("memory", now.memoryBytes()).param("limit", now.memoryLimitBytes())
                .param("disk", now.diskBytes()).param("total", now.diskTotalBytes()).param("own", ownDisk)
                .update();
        warn(run, machine, ownDisk, now);
        machine.before = now;
        machine.at = at;
    }

    private void warn(UUID run, Machine machine, boolean ownDisk, Consumption now) {
        if (machine.before != null && now.outOfMemory() > machine.before.outOfMemory()) {
            alerts.raise("out-of-memory:" + run, "Epi: a program in " + name(run) + " was ended, because the memory of "
                    + gigabytes(now.memoryLimitBytes()) + " was full. A project asks for more with 'resources' in .epi/epi.yaml.");
        }
        double memory = share(now.memoryBytes(), now.memoryLimitBytes());
        machine.timesFull = memory >= FULL ? machine.timesFull + 1 : 0;
        if (machine.timesFull >= TIMES && !machine.memorySaid) {
            machine.memorySaid = true;
            alerts.raise("memory:" + run, "Epi: " + name(run) + " uses " + percent(memory) + " of its "
                    + gigabytes(now.memoryLimitBytes()) + " of memory. When it is full, programs in it are ended.");
        } else if (memory < ENOUGH && machine.memorySaid) {
            machine.memorySaid = false;
            alerts.settle("memory:" + run);
        }
        // The disk of a person's computer is one of the parts of Epi that Health looks at.
        double disk = ownDisk ? share(now.diskBytes(), now.diskTotalBytes()) : 0;
        if (disk >= FULL && !machine.diskSaid) {
            machine.diskSaid = true;
            alerts.raise("disk:" + run, "Epi: the disk of " + name(run) + " is " + percent(disk) + " full, of "
                    + gigabytes(now.diskTotalBytes()) + ".");
        } else if (disk < ENOUGH && machine.diskSaid) {
            machine.diskSaid = false;
            alerts.settle("disk:" + run);
        }
    }

    private String name(UUID run) {
        return store.find(run).map(it -> it.workspaceId() == null ? "the run " + it.workflow() + " of " + it.project()
                : "the workspace " + it.project()).orElse("a run");
    }

    private static double share(long part, long whole) {
        return whole <= 0 ? 0 : Math.min(1, (double) part / whole);
    }

    private static String percent(double share) {
        return (int) (share * 100) + "%";
    }

    private static String gigabytes(long bytes) {
        return new java.text.DecimalFormat("0.#", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
                .format(bytes / (double) (1 << 30)) + " GB";
    }
}
