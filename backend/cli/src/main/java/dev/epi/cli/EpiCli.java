package dev.epi.cli;

import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfig;
import dev.epi.schema.EpiConfigParser;
import dev.epi.schema.InvalidConfigException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

@Command(name = "epi", description = "Runs project workflows in containers that are destroyed afterwards.",
        mixinStandardHelpOptions = true, version = "epi ${env:EPI_VERSION:-development}",
        subcommands = {EpiCli.App.class, EpiCli.Run.class, EpiCli.ListRuns.class, EpiCli.Logs.class, EpiCli.Diff.class, EpiCli.Results.class,
            EpiCli.Pause.class, WorkspaceCommands.Workspace.class, ConfigurationCommands.Configuration.class, SecretCommands.Secret.class, BudgetCommands.Budget.class, ModelCommands.Model.class, SkillsCommand.class, SkillSourceCommands.SkillSource.class, ToolsCommand.class, HealthCommand.class, TriggerCommands.Trigger.class, WorkspaceCommands.Shell.class, WorkspaceCommands.Preview.class,
            WorkspaceCommands.SshInto.class, WorkspaceCommands.SshConfig.class, WorkspaceCommands.SshProxy.class, EpiCli.Resume.class, EpiCli.Destroy.class, EpiCli.Validate.class, EpiCli.Approve.class, EpiCli.Audit.class})
public final class EpiCli {

    private static final int FAILED = 1;
    /** The run waits for a person. 2 is picocli's code for wrong arguments. */
    private static final int WAITING = 3;

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }

    static CommandLine commandLine() {
        return new CommandLine(new EpiCli()).setExecutionExceptionHandler((e, command, parsed) -> {
            if (e instanceof InvalidConfigException invalid) {
                command.getErr().println(command.getColorScheme().errorText("The project is not valid:"));
                invalid.problems().forEach(problem -> command.getErr().println("  " + problem));
            } else {
                String message = e.getMessage() == null ? e.toString() : e.getMessage();
                command.getErr().println(command.getColorScheme().errorText(message));
            }
            return FAILED;
        });
    }

    @Command(name = "app", description = "Print a link that opens the app in your browser and logs you in.",
            mixinStandardHelpOptions = true)
    static final class App implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.println(Backend.connect().loginLink());
            System.err.println("The link works once, within 2 minutes.");
            return 0;
        }
    }

    @Command(name = "run", description = "Run a workflow of a project.", mixinStandardHelpOptions = true)
    static final class Run implements Callable<Integer> {

        @Parameters(index = "0", description = "The project's folder. It must be a git repository.")
        Path project;

        @Parameters(index = "1", description = "The workflow to run, from .epi/epi.yaml.")
        String workflow;

        @Option(names = "--on", defaultValue = "local", description = "Where to run. Default: ${DEFAULT-VALUE}")
        String runner;

        @Option(names = "--input", paramLabel = "NAME=VALUE", description = "An input of the workflow. Repeatable.")
        Map<String, String> inputs = Map.of();

        @Option(names = "--out", description = "Folder for the kept files. Default: epi-results/<run id>")
        Path out;

        @Option(names = "--detach", description = "Return at once and let the run continue.")
        boolean detach;

        @Override
        public Integer call() throws Exception {
            List<String> requests = validate(project).requests().describe();
            Backend backend = Backend.connect();
            Path archive = Files.createTempFile("epi-project-", ".tar.gz");
            JsonNode run;
            try {
                ProjectFiles.pack(project, archive);
                String name = project.toRealPath().getFileName().toString();
                String source = new GitProject(project).source();
                try {
                    run = backend.start(name, source, workflow, runner, inputs, archive);
                } catch (Backend.ApprovalNeededException e) {
                    if (!askForApproval(source, requests, e.approvedBefore())) {
                        throw e;
                    }
                    backend.approve(source, requests);
                    run = backend.start(name, source, workflow, runner, inputs, archive);
                }
            } finally {
                Files.delete(archive);
            }
            UUID id = UUID.fromString(run.path("id").asString());
            if (!text(run, "branch").isEmpty()) {
                new GitProject(project).remember(id);
            }
            if (detach) {
                System.out.println(id);
                return 0;
            }
            System.err.println("Run " + id);
            return attend(backend, id, new LogPrinter(backend, id), out, project);
        }
    }

    @Command(name = "list", description = "Show the newest runs.", mixinStandardHelpOptions = true)
    static final class ListRuns implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-36s  %-20s  %-16s  %-7s  %-12s  %s%n",
                    "RUN", "PROJECT", "WORKFLOW", "ON", "STATE", "OUTCOME");
            for (JsonNode run : Backend.connect().list()) {
                System.out.printf("%-36s  %-20s  %-16s  %-7s  %-12s  %s%n", text(run, "id"), text(run, "project"),
                        text(run, "workflow"), text(run, "runner"), text(run, "state"), text(run, "outcome"));
            }
            return 0;
        }
    }

    @Command(name = "logs", description = "Show a run's log.", mixinStandardHelpOptions = true)
    static final class Logs implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Option(names = {"-f", "--follow"}, description = "Keep showing the log until the run is over.")
        boolean follow;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            if (follow) {
                return report(follow(backend, id, new LogPrinter(backend, id)));
            }
            new LogPrinter(backend, id).printNew();
            return 0;
        }
    }

    @Command(name = "diff", description = "Show what a paused or finished run changed in the project.",
            mixinStandardHelpOptions = true)
    static final class Diff implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Override
        public Integer call() throws Exception {
            byte[] patch = Backend.connect().patch(id);
            if (patch == null) {
                System.err.println("There are no changes to show. Only workflows that keep a branch have them.");
                return FAILED;
            }
            System.out.write(LogPrinter.withoutControlCharacters(patch));
            System.out.flush();
            return 0;
        }
    }

    @Command(name = "results", description = "Download the files that a run kept and create its branch.",
            mixinStandardHelpOptions = true)
    static final class Results implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Option(names = "--out", description = "Folder for the files. Default: epi-results/<run id>")
        Path out;

        @Option(names = "--project", defaultValue = ".", description = "The project's folder, for the branch.")
        Path project;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            JsonNode run = backend.get(id);
            if (!isOver(run)) {
                System.err.println("This run is not over yet.");
                return FAILED;
            }
            if (!saveResults(backend, id, out == null ? Path.of("epi-results", id.toString()) : out)) {
                System.err.println("This run kept no files.");
            }
            createBranch(backend, run, project);
            return 0;
        }
    }

    @Command(name = "pause", description = "Pause a run after the step that it is working on.",
            mixinStandardHelpOptions = true)
    static final class Pause implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Override
        public Integer call() throws Exception {
            Backend.connect().pause(id);
            System.err.println("The run pauses after its current step. Continue it with: epi resume " + id);
            return 0;
        }
    }

    @Command(name = "resume", description = "Continue a paused run.", mixinStandardHelpOptions = true)
    static final class Resume implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Option(names = "--out", description = "Folder for the kept files. Default: epi-results/<run id>")
        Path out;

        @Option(names = "--project", defaultValue = ".", description = "The project's folder, for the branch.")
        Path project;

        @Option(names = "--detach", description = "Return at once and let the run continue.")
        boolean detach;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            var log = new LogPrinter(backend, id);
            log.skipOld();
            JsonNode before = backend.get(id);
            backend.resume(id);
            if (detach) {
                return 0;
            }
            // Until the run has moved on, it still looks paused.
            while (isWaiting(backend.get(id)) && !log.printNew()) {
                Thread.sleep(200);
            }
            return attend(backend, id, log, out, project);
        }
    }

    @Command(name = "destroy", description = "Stop a run and destroy its container.", mixinStandardHelpOptions = true)
    static final class Destroy implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            backend.cancel(id);
            while (!isOver(backend.get(id))) {
                Thread.sleep(200);
            }
            return 0;
        }
    }

    @Command(name = "validate", description = "Check a project's files without running anything.",
            mixinStandardHelpOptions = true)
    static final class Validate implements Callable<Integer> {

        @Parameters(description = "The project's folder.")
        Path project;

        @Override
        public Integer call() throws Exception {
            validate(project);
            System.out.println("The project is valid.");
            return 0;
        }
    }

    @Command(name = "approve", description = "Approve what a project wants to reach outside its container.",
            mixinStandardHelpOptions = true)
    static final class Approve implements Callable<Integer> {

        @Parameters(description = "The project's folder.")
        Path project;

        @Override
        public Integer call() throws Exception {
            List<String> requests = validate(project).requests().describe();
            String source = new GitProject(project).source();
            Backend.connect().approve(source, requests);
            System.out.println("Approved for " + source + ":");
            requests.forEach(line -> System.out.println("  " + line));
            return 0;
        }
    }

    @Command(name = "audit", description = "Show what a run was granted and what it tried to reach.",
            mixinStandardHelpOptions = true)
    static final class Audit implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-7s  %-7s  %6s  %s%n", "KIND", "ALLOWED", "TIMES", "TARGET");
            for (JsonNode entry : Backend.connect().audit(id)) {
                System.out.printf("%-7s  %-7s  %6s  %s%n", text(entry, "kind"),
                        entry.path("allowed").asBoolean() ? "yes" : "NO", entry.path("times").asLong(),
                        LogPrinter.withoutControlCharacters(text(entry, "target")));
            }
            return 0;
        }
    }

    /** Shows exactly what would be approved. Without a person at a terminal, the answer is no. */
    static boolean askForApproval(String source, List<String> requests, List<String> approvedBefore) {
        System.err.println(source + " wants to:");
        for (String line : requests) {
            boolean added = !approvedBefore.isEmpty() && !approvedBefore.contains(line);
            System.err.println("  " + line + (added ? "   (new)" : ""));
        }
        approvedBefore.stream().filter(line -> !requests.contains(line))
                .forEach(line -> System.err.println("  no longer: " + line));
        if (System.console() == null) {
            System.err.println("Nobody is here to approve this.");
            return false;
        }
        String answer = System.console().readLine("Approve? [y/N] ");
        return answer != null && answer.strip().equalsIgnoreCase("y");
    }

    private static EpiConfig validate(Path project) throws IOException {
        for (String file : new String[] {EpiConfigParser.FILE, DevContainer.FILE}) {
            if (!Files.isRegularFile(project.resolve(file))) {
                throw new IllegalArgumentException("The project has no " + file);
            }
        }
        DevContainer.parse(Files.readString(project.resolve(DevContainer.FILE)));
        return new EpiConfigParser().parse(Files.readString(project.resolve(EpiConfigParser.FILE)));
    }

    /** Shows a run that keeps nothing until it is over. Ctrl-C stops it. */
    static int watch(Backend backend, UUID id) throws IOException, InterruptedException {
        System.err.println("Run " + id);
        var cancel = new Thread(() -> backend.cancelQuietly(id));
        Runtime.getRuntime().addShutdownHook(cancel);
        JsonNode run = follow(backend, id, new LogPrinter(backend, id));
        Runtime.getRuntime().removeShutdownHook(cancel);
        return report(run);
    }

    /** Shows a run until it is over or waits for a person, and saves what it kept. */
    private static int attend(Backend backend, UUID id, LogPrinter log, Path out, Path project)
            throws IOException, InterruptedException {
        // Ctrl-C stops the run too. If this process is killed, the run ends by itself in the backend.
        var cancel = new Thread(() -> backend.cancelQuietly(id));
        Runtime.getRuntime().addShutdownHook(cancel);
        JsonNode run = follow(backend, id, log);
        Runtime.getRuntime().removeShutdownHook(cancel);
        if (isOver(run)) {
            saveResults(backend, id, out == null ? Path.of("epi-results", id.toString()) : out);
            createBranch(backend, run, project);
        }
        return report(run);
    }

    /** @return the run, over or waiting for a person */
    private static JsonNode follow(Backend backend, UUID id, LogPrinter log) throws IOException, InterruptedException {
        while (true) {
            // The state first: once it is final, the log that follows is complete.
            JsonNode run = backend.get(id);
            log.printNew();
            if (isOver(run) || isWaiting(run)) {
                return run;
            }
            Thread.sleep(300);
        }
    }

    private static boolean saveResults(Backend backend, UUID id, Path target) throws IOException, InterruptedException {
        byte[] archive = backend.results(id);
        if (archive == null) {
            return false;
        }
        int count = ProjectFiles.unpack(archive, target);
        System.err.println("Saved " + count + (count == 1 ? " file to " : " files to ") + target);
        return true;
    }

    /** Turns what the run changed into a branch of the local repository. Pushing it is up to the person. */
    private static void createBranch(Backend backend, JsonNode run, Path folder) throws IOException, InterruptedException {
        String branch = text(run, "branch");
        if (branch.isEmpty()) {
            return;
        }
        UUID id = UUID.fromString(text(run, "id"));
        byte[] patch = backend.patch(id);
        var project = new GitProject(folder);
        if (patch == null || patch.length == 0) {
            project.forget(id);
            if (patch != null) {
                System.err.println("The run changed nothing, so there is no branch.");
            }
        } else if (project.createBranch(id, branch, text(run, "workflow") + " by Epi\n\nRun " + id, patch)) {
            System.err.println("Created the branch " + branch);
        } else {
            System.err.println("The branch " + branch + " was not created: this repository did not start the run,"
                    + " or has the branch already.");
        }
    }

    private static int report(JsonNode run) {
        PrintStream err = System.err;
        if (isWaiting(run)) {
            err.println("The run is paused: " + LogPrinter.withoutControlCharacters(text(run, "waitingFor")));
            err.println("Continue it with: epi resume " + text(run, "id"));
            return WAITING;
        }
        if (text(run, "outcome").equals("SUCCEEDED")) {
            err.println("Succeeded. The container is destroyed.");
            return 0;
        }
        err.println(text(run, "reason") + ". The container is destroyed.");
        return FAILED;
    }

    private static boolean isOver(JsonNode run) {
        return text(run, "state").equals("DESTROYED");
    }

    private static boolean isWaiting(JsonNode run) {
        return text(run, "state").equals("PAUSED") || text(run, "state").equals("SAVED");
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asString("");
    }
}
