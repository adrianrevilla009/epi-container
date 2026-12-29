package dev.epi.cli;

import java.io.IOException;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** Repositories that are saved once and then chosen for new workspaces. */
final class ConfigurationCommands {

    private ConfigurationCommands() {}

    @Command(name = "config", description = "Repositories that you saved to make workspaces from.",
            subcommands = {Save.class, ListAll.class, Delete.class}, mixinStandardHelpOptions = true)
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
            System.out.printf("%-20s  %-6s  %-6s  %-4s  %s%n", "NAME", "ON", "IDLE", "ROOT", "REPOSITORY");
            for (JsonNode each : Backend.connect().configurations()) {
                String branch = each.path("branch").asString();
                System.out.printf("%-20s  %-6s  %-6s  %-4s  %s%n", each.path("name").asString(),
                        each.path("runner").asString(), WorkspaceCommands.idle(each), each.path("root").asBoolean() ? "yes" : "no",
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

    static JsonNode find(Backend backend, String name) throws IOException, InterruptedException {
        for (JsonNode each : backend.configurations()) {
            if (each.path("name").asString().equals(name)) {
                return each;
            }
        }
        throw new IOException("There is no configuration '" + name + "'. See: epi config list");
    }
}
