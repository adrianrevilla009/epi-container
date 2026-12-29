package dev.epi.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** Models that a person runs themselves, such as with Ollama. */
final class ModelCommands {

    private ModelCommands() {}

    @Command(name = "model", description = "Models that you run yourself, such as with Ollama.",
            subcommands = {Add.class, ListAll.class, Test.class, Remove.class}, mixinStandardHelpOptions = true)
    static final class Model {}

    @Command(name = "add", description = "Add or replace a model.", mixinStandardHelpOptions = true)
    static final class Add implements Callable<Integer> {

        @Parameters(index = "0", description = "How you want to call it, such as qwen.")
        String name;

        @Parameters(index = "1", description = "What its server calls it, as in the output of 'ollama list'.")
        String model;

        @Option(names = "--url", defaultValue = "http://localhost:11434",
                description = "Where its server is. Default: ${DEFAULT-VALUE}, which is Ollama on your computer")
        String url;

        @Option(names = "--context", defaultValue = "64000",
                description = "How many tokens it takes in at once, as its server is set up. Default: ${DEFAULT-VALUE}")
        int context;

        @Override
        public Integer call() throws Exception {
            Backend.connect().putModel(name, url, model, context);
            System.out.println("Saved. Try it with: epi model test " + name);
            return 0;
        }
    }

    @Command(name = "list", description = "Show your models.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            System.out.printf("%-20s  %-30s  %8s  %s%n", "NAME", "MODEL", "CONTEXT", "SERVER");
            for (JsonNode each : Backend.connect().models()) {
                System.out.printf("%-20s  %-30s  %8d  %s%n", each.path("name").asString(), each.path("model").asString(),
                        each.path("context").asInt(), each.path("url").asString());
            }
            return 0;
        }
    }

    @Command(name = "test", description = "Ask a model something small. This also loads it, which can take minutes.",
            mixinStandardHelpOptions = true)
    static final class Test implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            JsonNode answer = Backend.connect().testModel(name);
            System.out.printf("It answered after %.1f seconds: %s%n", answer.path("milliseconds").asLong() / 1000.0,
                    LogPrinter.withoutControlCharacters(answer.path("text").asString()));
            return 0;
        }
    }

    @Command(name = "remove", description = "Remove a model. Its server keeps it.", mixinStandardHelpOptions = true)
    static final class Remove implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteModel(name);
            return 0;
        }
    }
}
