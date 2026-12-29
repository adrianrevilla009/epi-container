package dev.epi.cli;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** What starts a workflow without a person. */
final class TriggerCommands {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private TriggerCommands() {}

    @Command(name = "trigger", description = "Start a workflow at a time, or for new issues or pull requests on GitHub.",
            subcommands = {Save.class, ListAll.class, Start.class, Pause.class, Resume.class, Delete.class},
            mixinStandardHelpOptions = true)
    static final class Trigger {}

    /** Exactly one of these. */
    static final class Event {

        @Option(names = "--schedule", required = true, paramLabel = "CRON", description = "At these times: minute, hour, day,"
                + " month and weekday. \"0 9 * * 1-5\" is 9:00 from Monday to Friday.")
        String schedule;

        @Option(names = "--issues", required = true, description = "For each new issue.")
        boolean issues;

        @Option(names = "--pull-requests", required = true, description = "For each new pull request, and each new commit in one.")
        boolean pullRequests;
    }

    @Command(name = "save", description = "Add or replace a trigger.", mixinStandardHelpOptions = true)
    static final class Save implements Callable<Integer> {

        @Parameters(index = "0", description = "A short name, such as fix-issues.")
        String name;

        @Parameters(index = "1", description = "The repository's https address.")
        String url;

        @Parameters(index = "2", description = "The workflow to run, from .epi/epi.yaml.")
        String workflow;

        @ArgGroup(multiplicity = "1")
        Event event;

        @Option(names = "--zone", description = "The schedule's time zone, such as Europe/Madrid. Default: this computer's")
        String zone;

        @Option(names = "--label", description = "Only issues or pull requests with this label.")
        String label;

        @Option(names = "--branch", description = "The branch that the workflow comes from. For pull requests, only those"
                + " into this branch. Default: the repository's default branch, and all pull requests")
        String branch;

        @Option(names = "--input", paramLabel = "NAME=VALUE", description = "An input of the workflow. Repeatable. The value can"
                + " have {number}, {title}, {body}, {author} and {url}, and {branch}, {base} and {commit} of a pull request.")
        Map<String, String> inputs = Map.of();

        @Option(names = "--on", defaultValue = "local", description = "Where to run. Default: ${DEFAULT-VALUE}")
        String runner;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            var settings = new HashMap<String, Object>(Map.of("url", url, "workflow", workflow, "runner", runner, "inputs", inputs,
                    "event", event.schedule != null ? "SCHEDULE" : event.issues ? "ISSUE" : "PULL_REQUEST"));
            if (event.schedule != null) {
                settings.put("schedule", event.schedule);
                settings.put("zone", zone == null ? ZoneId.systemDefault().getId() : zone);
            } else if (zone != null) {
                settings.put("zone", zone);
            }
            settings.put("label", label);
            settings.put("branch", branch);
            Backend backend = Backend.connect();
            try {
                backend.saveTrigger(name, settings);
            } catch (Backend.ApprovalNeededException e) {
                approve(backend, url, e, approve);
                backend.saveTrigger(name, settings);
            }
            JsonNode saved = find(backend, name);
            System.out.println(saved.path("paused").asBoolean() ? "Saved. It is still paused"
                    : event.schedule != null ? "Saved. It starts next at " + time(saved.path("nextAt"))
                    : "Saved. It starts for what is new from now on");
            return 0;
        }
    }

    @Command(name = "list", description = "Show your triggers and what they started.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-20s  %-28s  %-16s  %-16s  %s%n", "NAME", "STARTS", "WORKFLOW", "NEXT", "REPOSITORY");
            for (JsonNode each : Backend.connect().triggers()) {
                boolean schedule = each.path("event").asString().equals("SCHEDULE");
                System.out.printf("%-20s  %-28s  %-16s  %-16s  %s%n", each.path("name").asString(), when(each),
                        each.path("workflow").asString(), each.path("paused").asBoolean() ? "paused"
                                : schedule ? time(each.path("nextAt")) : "when new", each.path("url").asString());
                if (!each.path("problem").asString("").isEmpty()) {
                    System.out.println("  Problem: " + LogPrinter.withoutControlCharacters(each.path("problem").asString()));
                }
                for (JsonNode item : each.path("newest")) {
                    System.out.println(LogPrinter.withoutControlCharacters("  " + time(item.path("at")) + "  "
                            + (schedule ? "" : item.path("item").asString().replaceFirst("(@.{10}).*", "$1") + "  ")
                            + (item.path("runId").asString("").isEmpty()
                                    ? item.path("state").asString().toLowerCase() + ": " + item.path("note").asString("")
                                    : "run " + item.path("runId").asString())));
                }
            }
            return 0;
        }

        private static String when(JsonNode trigger) {
            String label = trigger.path("label").asString();
            String only = label.isEmpty() ? "" : " with " + label;
            return switch (trigger.path("event").asString()) {
                case "SCHEDULE" -> trigger.path("schedule").asString();
                case "ISSUE" -> "issues" + only;
                default -> "pull requests" + only;
            };
        }
    }

    @Command(name = "start", description = "Start it now, also for something that it did not start for.",
            mixinStandardHelpOptions = true)
    static final class Start implements Callable<Integer> {

        @Parameters
        String name;

        @Option(names = "--number", description = "Of the issue or pull request.")
        Long number;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            JsonNode run;
            try {
                run = backend.startTrigger(name, number);
            } catch (Backend.ApprovalNeededException e) {
                approve(backend, find(backend, name).path("url").asString(), e, approve);
                run = backend.startTrigger(name, number);
            }
            System.out.println(run.path("id").asString());
            return 0;
        }
    }

    @Command(name = "pause", description = "Start nothing until it is resumed.", mixinStandardHelpOptions = true)
    static final class Pause implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().changeTrigger(name, "pause");
            return 0;
        }
    }

    @Command(name = "resume", description = "Go on, without what came in the meantime.", mixinStandardHelpOptions = true)
    static final class Resume implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().changeTrigger(name, "resume");
            return 0;
        }
    }

    @Command(name = "delete", description = "Remove a trigger. Its runs stay.", mixinStandardHelpOptions = true)
    static final class Delete implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteTrigger(name);
            return 0;
        }
    }

    /** @param given whether the person approved it in the command already */
    private static void approve(Backend backend, String url, Backend.ApprovalNeededException needed, boolean given)
            throws IOException, InterruptedException {
        String source = url.replaceFirst("\\.git$", "");
        if (!given && !EpiCli.askForApproval(source, needed.requests(), needed.approvedBefore())) {
            throw needed;
        }
        backend.approve(source, needed.requests());
    }

    private static JsonNode find(Backend backend, String name) throws IOException, InterruptedException {
        for (JsonNode each : backend.triggers()) {
            if (each.path("name").asString().equals(name)) {
                return each;
            }
        }
        throw new IOException("There is no trigger '" + name + "'");
    }

    private static String time(JsonNode instant) {
        return TIME.format(Instant.parse(instant.asString()));
    }
}
