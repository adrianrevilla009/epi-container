package dev.epi.cli;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** Repositories that are saved once and then chosen for new workspaces. */
final class ConfigurationCommands {

    private ConfigurationCommands() {}

    @Command(name = "config", description = "Repositories that you saved to make workspaces from.",
            subcommands = {Save.class, ListAll.class, Check.class, Delete.class}, mixinStandardHelpOptions = true)
    static final class Configuration {}

    @Command(name = "save", description = "Add or replace a configuration.", mixinStandardHelpOptions = true)
    static final class Save implements Callable<Integer> {

        @Parameters(index = "0", description = "A short name, such as my-shop.")
        String name;

        @Parameters(index = "1", description = "The repository's https address.")
        String url;

        @Mixin
        WorkspaceCommands.Settings settings;

        @Override
        public Integer call() throws Exception {
            var saved = settings.given();
            saved.put("url", url);
            Backend.connect().saveConfiguration(name, saved);
            System.out.println("Saved. Use it with: epi workspace create <name> --config " + name);
            return 0;
        }
    }

    @Command(name = "list", description = "Show your configurations.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-20s  %-6s  %-6s  %-4s  %-16s  %s%n", "NAME", "ON", "IDLE", "ROOT", "MODEL", "REPOSITORY");
            for (JsonNode each : Backend.connect().configurations()) {
                String branch = each.path("branch").asString();
                System.out.printf("%-20s  %-6s  %-6s  %-4s  %-16s  %s%n", each.path("name").asString(),
                        each.path("runner").asString(), WorkspaceCommands.idle(each), each.path("root").asBoolean() ? "yes" : "no",
                        each.path("model").asString().isEmpty() ? "-" : each.path("model").asString(),
                        LogPrinter.withoutControlCharacters(
                                each.path("url").asString() + (branch.isEmpty() ? "" : " (" + branch + ")")));
            }
            return 0;
        }
    }

    @Command(name = "delete", description = "Remove a configuration. Workspaces made from it stay.",
            mixinStandardHelpOptions = true)
    static final class Delete implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteConfiguration(name);
            return 0;
        }
    }

    @Command(name = "check", description = "Say what is wrong with a repository's files, without starting anything.",
            mixinStandardHelpOptions = true)
    static final class Check implements Callable<Integer> {

        @Parameters(description = "A configuration from: epi config list. Or a repository's https address.")
        String nameOrUrl;

        @Mixin
        WorkspaceCommands.Settings settings;

        @Option(names = "--build", description = "Then also build the image and carry out the setup, in a machine that is"
                + " destroyed afterwards.")
        boolean build;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you. For --build.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            var wanted = new HashMap<String, Object>(nameOrUrl.contains("://")
                    ? Map.of("url", nameOrUrl) : settings(find(backend, nameOrUrl)));
            wanted.putAll(settings.given());
            JsonNode result = backend.check(wanted);
            System.out.println("Commit " + result.path("commit").asString().substring(0, 10));
            print("Problems", result.path("problems"));
            print("Warnings", result.path("warnings"));
            print("It asks for", result.path("requests"));
            print("Workflows", result.path("workflows"));
            if (!result.path("problems").isEmpty()) {
                return 1;
            }
            System.out.println("The files are valid.");
            if (!build) {
                return 0;
            }
            JsonNode run;
            try {
                run = backend.tryOut(wanted);
            } catch (Backend.ApprovalNeededException e) {
                String source = wanted.get("url").toString().replaceFirst("\\.git$", "");
                if (!(approve || EpiCli.askForApproval(source, e.requests(), e.approvedBefore()))) {
                    throw e;
                }
                backend.approve(source, e.requests());
                run = backend.tryOut(wanted);
            }
            return EpiCli.watch(backend, UUID.fromString(run.path("id").asString()));
        }

        private static void print(String title, JsonNode lines) {
            if (!lines.isEmpty()) {
                System.out.println(title + ":");
                lines.forEach(line -> System.out.println("  " + LogPrinter.withoutControlCharacters(line.asString())));
            }
        }
    }

    /** What a new workspace takes over. */
    static Map<String, Object> settings(JsonNode saved) {
        return Map.of("url", saved.path("url").asString(), "branch", saved.path("branch").asString(),
                "runner", saved.path("runner").asString(), "idleSeconds", saved.path("idleSeconds").asLong(),
                "root", saved.path("root").asBoolean(), "model", saved.path("model").asString());
    }

    static JsonNode find(Backend backend, String name) throws IOException, InterruptedException {
        for (JsonNode each : backend.configurations()) {
            if (each.path("name").asString().equals(name)) {
                return each;
            }
        }
        throw new IOException("There is no configuration '" + name + "'. See: epi config list");
    }
}
