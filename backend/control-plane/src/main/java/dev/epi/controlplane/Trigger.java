package dev.epi.controlplane;

import java.time.Instant;
import java.util.UUID;

/**
 * Starts a workflow without a person.
 *
 * @param branch for a pull request, the branch it goes into; otherwise the one that the workflow comes from. Can be empty
 * @param inputs of the workflow, as JSON
 * @param schedule a cron expression, in {@code zone}; both are empty for the other events
 * @param label an issue or pull request must have it. Can be empty
 * @param nextAt when to look at it next. For a schedule, when it is due
 * @param problem what went wrong the last time, or null
 */
record Trigger(UUID id, String name, Event event, String url, String branch, String workflow, String runner, String inputs,
        String schedule, String zone, String label, boolean paused, Instant nextAt, String problem) {

    enum Event { SCHEDULE, ISSUE, PULL_REQUEST }
}
