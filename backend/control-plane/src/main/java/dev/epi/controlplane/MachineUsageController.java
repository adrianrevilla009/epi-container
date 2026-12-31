package dev.epi.controlplane;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What the container of a run or workspace used. {@link MachineUsage} measures it. */
@RestController
class MachineUsageController {

    /** The newest, with what it may use. {@code cpu} is null right after the start. */
    record Now(Instant at, Double cpu, double cpuLimit, long memoryBytes, long memoryLimitBytes, long diskBytes,
            long diskTotalBytes, boolean ownDisk) {}

    /** The CPUs that were busy on average, and the most memory and disk. Null if nothing was measured then. */
    record Slot(Instant from, Instant to, Double cpu, Long memoryBytes, Long diskBytes) {}

    private record Measured(Instant slot, Double cpu, long memoryBytes, long diskBytes) {}

    /** @param now null if nothing was measured in this time */
    record View(Now now, List<Slot> slots) {}

    private static final int MIN_SLOTS = 10;

    private final JdbcClient db;
    private final RunStore runs;
    private final Workspaces workspaces;

    MachineUsageController(JdbcClient db, RunStore runs, Workspaces workspaces) {
        this.db = db;
        this.runs = runs;
        this.workspaces = workspaces;
    }

    /** The last hours of a run, which can be over. */
    @GetMapping("/v1/runs/{id}/usage")
    View ofRun(@PathVariable UUID id, @RequestParam(defaultValue = "1") int hours) {
        runs.find(id).orElseThrow(() -> new BadRequestException("There is no run " + id));
        return view("run_id = :id", id, hours, true);
    }

    /** The last hours of a workspace, with all its starts. */
    @GetMapping("/v1/workspaces/{name}/usage")
    View ofWorkspace(@PathVariable String name, @RequestParam(defaultValue = "1") int hours) {
        return view("run_id in (select id from runs where workspace_id = :id)", workspaces.id(name), hours, false);
    }

    private View view(String which, UUID id, int hours, boolean asLongAsItWas) {
        if (hours < 1 || hours > 168) {
            throw new BadRequestException("'hours' is between 1 and 168");
        }
        Now now = db.sql("select at, u.cpu, r.cpu as cpu_limit, u.memory_bytes, memory_limit_bytes, disk_bytes, disk_total_bytes, own_disk"
                + " from machine_usage u join runs r on r.id = run_id where " + which + " order by at desc limit 1")
                .param("id", id).query(Now.class).optional().orElse(null);
        if (now == null) {
            return new View(null, List.of());
        }
        // Up to 60 or so for each graph.
        Duration step = hours == 1 ? Duration.ofMinutes(1) : Duration.ofMinutes(hours <= 24 ? 30 : 180);
        long seconds = step.toSeconds();
        Instant end = asLongAsItWas ? now.at() : Instant.now();
        long last = Math.floorDiv(end.getEpochSecond(), seconds);
        long first = last - Duration.ofHours(hours).dividedBy(step) + 1;
        List<Measured> found = db.sql("select to_timestamp(floor(extract(epoch from at) / :step) * :step) as slot,"
                + " avg(cpu) as cpu, max(memory_bytes) as memory_bytes, max(disk_bytes) as disk_bytes from machine_usage"
                + " where at >= :since and at < :until and " + which + " group by slot order by slot")
                .param("id", id).param("step", seconds, Types.BIGINT)
                .param("since", Instant.ofEpochSecond(first * seconds).atOffset(ZoneOffset.UTC))
                .param("until", Instant.ofEpochSecond((last + 1) * seconds).atOffset(ZoneOffset.UTC))
                .query(Measured.class).list();
        if (asLongAsItWas && !found.isEmpty()) {
            first = Math.max(first, Math.min(last - MIN_SLOTS + 1, found.getFirst().slot().getEpochSecond() / seconds));
        }
        List<Slot> slots = new ArrayList<>();
        for (long i = first; i <= last; i++) {
            Instant from = Instant.ofEpochSecond(i * seconds);
            Measured there = found.stream().filter(each -> each.slot().equals(from)).findFirst().orElse(null);
            slots.add(there == null ? new Slot(from, from.plus(step), null, null, null)
                    : new Slot(from, from.plus(step), there.cpu(), there.memoryBytes(), there.diskBytes()));
        }
        return new View(now, slots);
    }
}
