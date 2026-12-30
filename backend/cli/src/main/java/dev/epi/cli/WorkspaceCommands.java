package dev.epi.cli;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** The commands for machines that a person works in. */
final class WorkspaceCommands {

    private WorkspaceCommands() {}

    @Command(name = "workspace", description = "Machines that you work in.", mixinStandardHelpOptions = true,
            subcommands = {Create.class, Edit.class, ListAll.class, Start.class, Stop.class, Delete.class})
    static final class Workspace {}

    /** The settings of a machine. What is not given stays out, so that the backend or a configuration decides it. */
    static final class Settings {

        @Option(names = "--branch", description = "A branch or tag. Empty: the repository's default branch")
        String branch;

        @Option(names = "--on", description = "Where to run, such as local or aws.")
        String runner;

        @Option(names = "--idle", description = "Stop the machine after this long without use, such as 45m or 2h.")
        String idle;

        @Option(names = "--root", negatable = true, description = "Give the machine root (sudo) and Docker. What runs"
                + " in it can then take control of the computer, so only for repositories that you trust.")
        Boolean root;

        @Option(names = "--model", description = "What the AI programs start with: one of yours from 'epi model list', and then"
                + " only those can be used, or one of Claude's. Empty: their own default")
        String model;

        @Option(names = "--skills", split = ",", paramLabel = "NAME", description = "Public skills for the AI programs, with"
                + " commas between them. See: epi skills. They replace the ones before. Empty: none")
        List<String> skills;

        @Option(names = "--tools", split = ",", paramLabel = "NAME", description = "Programs to install, such as github,java:21."
                + " See: epi tools. It lists the hosts that you allow with each. They replace the ones before. Empty: none")
        List<String> tools;

        Map<String, Object> given() {
            var given = new HashMap<String, Object>();
            if (branch != null) {
                given.put("branch", branch);
            }
            if (runner != null) {
                given.put("runner", runner);
            }
            if (idle != null) {
                given.put("idleSeconds", seconds(idle));
            }
            if (root != null) {
                given.put("root", root);
            }
            if (model != null) {
                given.put("model", model);
            }
            if (skills != null) {
                given.put("skills", names(skills));
            }
            if (tools != null) {
                given.put("tools", names(tools));
            }
            return given;
        }

        private static List<String> names(List<String> given) {
            return given.stream().map(String::strip).filter(name -> !name.isEmpty()).toList();
        }
    }

    @Command(name = "create", description = "Save a workspace, from an address or a saved configuration.",
            mixinStandardHelpOptions = true)
    static final class Create implements Callable<Integer> {

        @Parameters(index = "0", description = "A short name, such as my-shop.")
        String name;

        @Parameters(index = "1", arity = "0..1", description = "The repository's https address, if there is no --config.")
        String url;

        @Option(names = "--config", description = "A configuration from: epi config list. Other options win over it.")
        String configuration;

        @Mixin
        Settings settings;

        @Override
        public Integer call() throws Exception {
            if ((url == null) == (configuration == null)) {
                throw new IllegalArgumentException("Give either the repository's address or --config");
            }
            Backend backend = Backend.connect();
            var workspace = new HashMap<String, Object>();
            if (configuration == null) {
                workspace.put("url", url);
            } else {
                JsonNode saved = ConfigurationCommands.find(backend, configuration);
                workspace.putAll(ConfigurationCommands.settings(saved));
            }
            workspace.putAll(settings.given());
            workspace.put("name", name);
            backend.createWorkspace(workspace);
            System.out.println("Created. Start it with: epi workspace start " + name);
            return 0;
        }
    }

    @Command(name = "edit", description = "Change the settings of a stopped workspace. It keeps its project folder.",
            mixinStandardHelpOptions = true)
    static final class Edit implements Callable<Integer> {

        @Parameters
        String name;

        @Mixin
        Settings settings;

        @Override
        public Integer call() throws Exception {
            if (settings.given().isEmpty()) {
                throw new IllegalArgumentException("Say what to change: --branch, --on, --idle, --model, --skills, --tools, --root or --no-root");
            }
            Backend.connect().changeWorkspace(name, settings.given());
            System.out.println("Changed. It applies when you start it.");
            return 0;
        }
    }

    static String idle(JsonNode settings) {
        return Duration.ofSeconds(settings.path("idleSeconds").asLong()).toString().substring(2).toLowerCase();
    }

    /** On a line of its own, because there can be many. */
    static void printTicks(JsonNode settings) {
        for (String kind : List.of("Tools", "Skills")) {
            List<String> ticked = texts(settings.path(kind.toLowerCase(Locale.ROOT)));
            if (!ticked.isEmpty()) {
                System.out.println("  " + kind + ": " + String.join(",", ticked));
            }
        }
    }

    static List<String> texts(JsonNode list) {
        return list.valueStream().map(JsonNode::asString).toList();
    }

    static long seconds(String text) {
        if (!text.matches("[1-9][0-9]{0,5}(s|m|h|d)")) {
            throw new IllegalArgumentException("Write a time such as 90s, 45m, 2h or 1d");
        }
        long number = Long.parseLong(text.substring(0, text.length() - 1));
        return switch (text.charAt(text.length() - 1)) {
            case 's' -> Duration.ofSeconds(number).toSeconds();
            case 'm' -> Duration.ofMinutes(number).toSeconds();
            case 'h' -> Duration.ofHours(number).toSeconds();
            default -> Duration.ofDays(number).toSeconds();
        };
    }

    @Command(name = "list", description = "Show your workspaces.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-20s  %-8s  %-6s  %-6s  %s%n", "NAME", "STATE", "ON", "IDLE", "REPOSITORY");
            for (JsonNode each : Backend.connect().workspaces()) {
                System.out.printf("%-20s  %-8s  %-6s  %-6s  %s%n", each.path("name").asString(),
                        each.path("state").asString(), each.path("runner").asString(), idle(each),
                        LogPrinter.withoutControlCharacters(each.path("url").asString()));
                printTicks(each);
            }
            return 0;
        }
    }

    @Command(name = "start", description = "Start the machine of a workspace.", mixinStandardHelpOptions = true)
    static final class Start implements Callable<Integer> {

        @Parameters
        String name;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            start(Backend.connect(), name, approve);
            System.err.println("Ready. Open a terminal with: epi shell " + name);
            System.err.println("Or add it to your SSH configuration with: epi ssh-config " + name);
            return 0;
        }
    }

    /** Starts a workspace if it is stopped, and returns once it can be used. */
    static void start(Backend backend, String name, boolean approve) throws IOException, InterruptedException {
        JsonNode workspace = backend.workspace(name);
        if (workspace.path("state").asString().equals("RUNNING")) {
            return;
        }
        try {
            workspace = backend.startWorkspace(name);
        } catch (Backend.ApprovalNeededException e) {
            String source = workspace.path("url").asString().replaceFirst("\\.git$", "");
            if (!(approve || EpiCli.askForApproval(source, e.requests(), e.approvedBefore()))) {
                throw new IOException("Not approved. To approve it: epi workspace start " + name + " --approve", e);
            }
            backend.approve(source, e.requests());
            workspace = backend.startWorkspace(name);
        }
        UUID run = UUID.fromString(workspace.path("run").asString());
        var log = new LogPrinter(backend, run);
        while (true) {
            String state = backend.workspace(name).path("state").asString();
            log.printNew();
            if (state.equals("RUNNING")) {
                return;
            }
            if (state.equals("STOPPED")) {
                throw new IOException(LogPrinter.withoutControlCharacters(
                        backend.workspace(name).path("problem").asString("It did not start")));
            }
            Thread.sleep(300);
        }
    }

    @Command(name = "stop", description = "Save the project folder and remove the machine.", mixinStandardHelpOptions = true)
    static final class Stop implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            backend.stopWorkspace(name);
            for (int i = 0; i < 600; i++) {
                if (backend.workspace(name).path("state").asString().equals("STOPPED")) {
                    System.err.println("Stopped");
                    return 0;
                }
                Thread.sleep(300);
            }
            System.err.println("It is still stopping. See: epi logs " + backend.workspace(name).path("run").asString());
            return 1;
        }
    }

    @Command(name = "delete", description = "Remove a stopped workspace and its saved project folder.",
            mixinStandardHelpOptions = true)
    static final class Delete implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteWorkspace(name);
            return 0;
        }
    }

    @Command(name = "shell", description = "Open a terminal in a workspace. It goes on when you leave it.",
            mixinStandardHelpOptions = true)
    static final class Shell implements Callable<Integer> {

        @Parameters(index = "0")
        String name;

        @Option(names = "--terminal", defaultValue = "main",
                description = "The terminal's name; each keeps running by itself. Default: ${DEFAULT-VALUE}")
        String terminal;

        @Override
        public Integer call() throws Exception {
            if (!terminal.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,31}")) {
                throw new IllegalArgumentException("A terminal's name has letters, digits, '-' and '_'");
            }
            start(Backend.connect(), name, false);
            return Ssh.run(name, List.of("-t"), List.of("/epi/agent", "attach", "-tty", terminal));
        }
    }

    @Command(name = "preview", description = "Print a link that opens a web app of a running workspace in your browser.",
            mixinStandardHelpOptions = true)
    static final class Preview implements Callable<Integer> {

        @Parameters(index = "0")
        String name;

        @Parameters(index = "1", arity = "0..1", description = "The app's port. Not needed if there is only one.")
        Integer port;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            if (port == null) {
                List<Integer> ports = backend.ports(name);
                if (ports.isEmpty()) {
                    throw new IOException("Nothing listens on a port in " + name + " yet. Start your app there first");
                }
                if (ports.size() > 1) {
                    throw new IOException("Say which port: " + ports.stream().map(String::valueOf).collect(Collectors.joining(", ")));
                }
                port = ports.getFirst();
            }
            System.out.println(backend.previewLink(name, port));
            System.err.println("The link works once, within 2 minutes. The page it opens then works for 12 hours.");
            return 0;
        }
    }

    @Command(name = "ssh", description = "Connect to a workspace with SSH.", mixinStandardHelpOptions = true)
    static final class SshInto implements Callable<Integer> {

        @Parameters(index = "0")
        String name;

        @Parameters(index = "1..*", description = "A command to run instead of a shell.")
        List<String> command = new ArrayList<>();

        @Option(names = "-L", paramLabel = "port:host:port", description = "Forward a port, as ssh does.")
        List<String> forward = new ArrayList<>();

        @Override
        public Integer call() throws Exception {
            // What a start prints must not mix with what the command prints.
            var screen = System.out;
            System.setOut(System.err);
            try {
                start(Backend.connect(), name, false);
            } finally {
                System.setOut(screen);
            }
            var extra = new ArrayList<String>();
            forward.forEach(port -> extra.addAll(List.of("-L", port)));
            return Ssh.run(name, extra, command);
        }
    }

    @Command(name = "ssh-config", description = "Print what to add to ~/.ssh/config, for VS Code and other editors.",
            mixinStandardHelpOptions = true)
    static final class SshConfig implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().workspace(name);
            System.out.println("Host epi-" + name);
            Ssh.options(name).forEach(option -> System.out.println("  " + option));
            return 0;
        }
    }

    @Command(name = "ssh-proxy", hidden = true, description = "Used by ssh.")
    static final class SshProxy implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            // An editor that connects to a stopped workspace starts it. Nothing may go to stdout but SSH.
            if (!backend.workspace(name).path("state").asString().equals("RUNNING")) {
                var screen = System.out;
                System.setOut(System.err);
                try {
                    start(backend, name, false);
                } finally {
                    System.setOut(screen);
                }
            }
            Ssh.proxy(backend, name, System.in, System.out);
            return 0;
        }
    }
}
