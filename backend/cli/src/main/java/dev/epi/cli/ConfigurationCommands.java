package dev.epi.cli;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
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
            subcommands = {Save.class, ListAll.class, Check.class, Prebuild.class, Delete.class}, mixinStandardHelpOptions = true)
    static final class Configuration {}

    @Command(name = "save", description = "Add or replace a configuration.", mixinStandardHelpOptions = true)
    static final class Save implements Callable<Integer> {

        @Parameters(index = "0", description = "A short name, such as my-shop.")
        String name;

        @Parameters(index = "1", description = "The repository's https address.")
        String url;

        @Mixin
        WorkspaceCommands.Settings settings;

        @Option(names = "--prebuild", description = "Keep a project folder ready, cloned and with its hooks carried out, so that"
                + " new workspaces start sooner. It is made again for each new commit, and once a day.")
        boolean prebuild;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you. For --prebuild.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            var saved = settings.given();
            saved.put("url", url);
            saved.put("prebuild", prebuild);
            Backend backend = Backend.connect();
            withApproval(backend, url, approve, () -> {
                backend.saveConfiguration(name, saved);
                return null;
            });
            System.out.println("Saved. Use it with: epi workspace create <name> --config " + name);
            return 0;
        }
    }

    @Command(name = "list", description = "Show your configurations.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-20s  %-6s  %-6s  %-4s  %-16s  %-8s  %s%n", "NAME", "ON", "IDLE", "ROOT", "MODEL",
                    "PREBUILT", "REPOSITORY");
            for (JsonNode each : Backend.connect().configurations()) {
                String branch = each.path("branch").asString();
                JsonNode newest = each.path("prebuilds").path(0);
                System.out.printf("%-20s  %-6s  %-6s  %-4s  %-16s  %-8s  %s%n", each.path("name").asString(),
                        each.path("runner").asString(), WorkspaceCommands.idle(each), each.path("root").asBoolean() ? "yes" : "no",
                        each.path("model").asString().isEmpty() ? "-" : each.path("model").asString(),
                        !each.path("prebuild").asBoolean() ? "-" : newest.isMissingNode() ? "waiting"
                                : newest.path("state").asString().toLowerCase(Locale.ROOT),
                        LogPrinter.withoutControlCharacters(
                                each.path("url").asString() + (branch.isEmpty() ? "" : " (" + branch + ")")));
                WorkspaceCommands.printTicks(each);
                if (newest.path("state").asString("").equals("FAILED")) {
                    System.out.println("  " + LogPrinter.withoutControlCharacters(newest.path("problem").asString(""))
                            + (newest.path("runId").isNull() ? "" : ". See: epi logs " + newest.path("runId").asString()));
                }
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
            JsonNode run = withApproval(backend, wanted.get("url").toString(), approve, () -> backend.tryOut(wanted));
            return EpiCli.watch(backend, UUID.fromString(run.path("id").asString()));
        }

        private static void print(String title, JsonNode lines) {
            if (!lines.isEmpty()) {
                System.out.println(title + ":");
                lines.forEach(line -> System.out.println("  " + LogPrinter.withoutControlCharacters(line.asString())));
            }
        }
    }

    @Command(name = "prebuild", description = "Make a new prebuilt project folder now, for a configuration saved with"
            + " --prebuild.", mixinStandardHelpOptions = true)
    static final class Prebuild implements Callable<Integer> {

        @Parameters
        String name;

        @Option(names = "--approve", description = "Approve what the project asks for, without asking you.")
        boolean approve;

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            String url = find(backend, name).path("url").asString();
            JsonNode run = withApproval(backend, url, approve, () -> backend.prebuild(name));
            return EpiCli.watch(backend, UUID.fromString(run.path("id").asString()));
        }
    }

    /** Does something, after asking for approval if it needs that. */
    private static <T> T withApproval(Backend backend, String url, boolean approve, Callable<T> action) throws Exception {
        try {
            return action.call();
        } catch (Backend.ApprovalNeededException e) {
            String source = url.replaceFirst("\\.git$", "");
            if (!(approve || EpiCli.askForApproval(source, e.requests(), e.approvedBefore()))) {
                throw e;
            }
            backend.approve(source, e.requests());
            return action.call();
        }
    }

    /** What a new workspace takes over. */
    static Map<String, Object> settings(JsonNode saved) {
        return Map.of("url", saved.path("url").asString(), "branch", saved.path("branch").asString(),
                "runner", saved.path("runner").asString(), "idleSeconds", saved.path("idleSeconds").asLong(),
                "root", saved.path("root").asBoolean(), "model", saved.path("model").asString(),
                "skills", WorkspaceCommands.texts(saved.path("skills")), "tools", WorkspaceCommands.texts(saved.path("tools")));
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
