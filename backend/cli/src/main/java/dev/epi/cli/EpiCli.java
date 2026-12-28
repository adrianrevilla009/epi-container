package dev.epi.cli;

import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfigParser;
import dev.epi.schema.InvalidConfigException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

@Command(name = "epi", description = "Runs project workflows in containers that are destroyed afterwards.",
        mixinStandardHelpOptions = true, version = "epi 0.1",
        subcommands = {EpiCli.Run.class, EpiCli.ListRuns.class, EpiCli.Logs.class, EpiCli.Results.class,
            EpiCli.Destroy.class, EpiCli.Validate.class})
public final class EpiCli {

    private static final int FAILED = 1;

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
            validate(project);
            Backend backend = Backend.connect();
            Path archive = Files.createTempFile("epi-project-", ".tar.gz");
            JsonNode run;
            try {
                ProjectFiles.pack(project, archive);
                String name = project.toRealPath().getFileName().toString();
                run = backend.start(name, workflow, runner, inputs, archive);
            } finally {
                Files.delete(archive);
            }
            UUID id = UUID.fromString(run.path("id").asString());
            if (detach) {
                System.out.println(id);
                return 0;
            }
            System.err.println("Run " + id);
            // Ctrl-C stops the run too. If this process is killed, the run ends by itself in the backend.
            var cancel = new Thread(() -> backend.cancelQuietly(id));
            Runtime.getRuntime().addShutdownHook(cancel);
            JsonNode over = follow(backend, id);
            Runtime.getRuntime().removeShutdownHook(cancel);

            saveResults(backend, id, out == null ? Path.of("epi-results", id.toString()) : out);
            return report(over);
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
                return report(follow(backend, id));
            }
            new LogPrinter(backend, id).printNew();
            return 0;
        }
    }

    @Command(name = "results", description = "Download the files that a run kept.", mixinStandardHelpOptions = true)
    static final class Results implements Callable<Integer> {

        @Parameters(description = "The run's id.")
        UUID id;

        @Option(names = "--out", description = "Folder for the files. Default: epi-results/<run id>")
        Path out;

        @Override
        public Integer call() throws Exception {
            boolean found = saveResults(Backend.connect(), id, out == null ? Path.of("epi-results", id.toString()) : out);
            if (!found) {
                System.err.println("This run kept no files.");
            }
            return found ? 0 : FAILED;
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

    private static void validate(Path project) throws IOException {
        for (String file : new String[] {EpiConfigParser.FILE, DevContainer.FILE}) {
            if (!Files.isRegularFile(project.resolve(file))) {
                throw new IllegalArgumentException("The project has no " + file);
            }
        }
        new EpiConfigParser().parse(Files.readString(project.resolve(EpiConfigParser.FILE)));
        DevContainer.parse(Files.readString(project.resolve(DevContainer.FILE)));
    }

    private static JsonNode follow(Backend backend, UUID id) throws IOException, InterruptedException {
        var log = new LogPrinter(backend, id);
        while (true) {
            // The state first: once it is final, the log that follows is complete.
            JsonNode run = backend.get(id);
            log.printNew();
            if (isOver(run)) {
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

    private static int report(JsonNode run) {
        PrintStream err = System.err;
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

    private static String text(JsonNode node, String field) {
        return node.path(field).asString("");
    }
}
