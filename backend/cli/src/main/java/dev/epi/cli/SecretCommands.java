package dev.epi.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/** The secrets that Epi keeps encrypted. Their values can be set and removed, but never shown. */
final class SecretCommands {

    @Command(name = "secret", description = "Keep secrets, such as tokens for MCP servers, encrypted in Epi.",
            subcommands = {Set.class, ListNames.class, Remove.class}, mixinStandardHelpOptions = true)
    static final class Secret {}

    @Command(name = "set", description = "Add or replace a secret. The value is asked for, or read from stdin.")
    static final class Set implements Callable<Integer> {

        @Parameters(index = "0", description = "Such as ANTHROPIC_API_KEY.")
        String name;

        @Option(names = "--workspace", description = "Only for this workspace. Default: for all")
        String workspace;

        @Override
        public Integer call() throws Exception {
            Backend.connect().putSecret(workspace, name, read(name));
            System.out.println("Saved.");
            return 0;
        }

        /** Not an argument, which other programs and the shell's history would see. */
        private static String read(String name) throws IOException {
            if (System.console() != null) {
                char[] typed = System.console().readPassword("Value of %s: ", name);
                return typed == null ? "" : new String(typed);
            }
            return new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    @Command(name = "list", description = "Show the names of the secrets.")
    static final class ListNames implements Callable<Integer> {

        @Option(names = "--workspace", description = "Those of this workspace. Default: those for all")
        String workspace;

        @Override
        public Integer call() throws Exception {
            Backend.connect().secrets(workspace).forEach(secret -> System.out.println(secret.path("name").asString()));
            return 0;
        }
    }

    @Command(name = "remove", description = "Remove a secret.")
    static final class Remove implements Callable<Integer> {

        @Parameters(index = "0")
        String name;

        @Option(names = "--workspace", description = "The one of this workspace. Default: the one for all")
        String workspace;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteSecret(workspace, name);
            return 0;
        }
    }
}
