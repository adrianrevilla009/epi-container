package dev.epi.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** A person's own repositories with skills. */
final class SkillSourceCommands {

    private SkillSourceCommands() {}

    @Command(name = "skill-source", description = "Your own git repositories with skills for the AI programs.",
            subcommands = {Add.class, ListAll.class, Update.class, Remove.class}, mixinStandardHelpOptions = true)
    static final class SkillSource {}

    @Command(name = "add", description = "Add or replace a repository, and copy its skills.", mixinStandardHelpOptions = true)
    static final class Add implements Callable<Integer> {

        @Parameters(index = "0", description = "Goes before the name of each skill, as in team:code-style.")
        String name;

        @Parameters(index = "1", description = "The git address, such as https://github.com/you/skills.")
        String url;

        @Option(names = "--branch", defaultValue = "", description = "A branch or tag. Default: the default branch")
        String branch;

        @Override
        public Integer call() throws Exception {
            show(Backend.connect().putSkillSource(name, url, branch));
            return 0;
        }
    }

    @Command(name = "list", description = "Show your sources and their skills.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            Backend.connect().skillSources().forEach(SkillSourceCommands::show);
            return 0;
        }
    }

    @Command(name = "update", description = "Copy the skills of the newest commit.", mixinStandardHelpOptions = true)
    static final class Update implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            show(Backend.connect().updateSkillSource(name));
            return 0;
        }
    }

    @Command(name = "remove", description = "Remove a source that no workspace or configuration uses.", mixinStandardHelpOptions = true)
    static final class Remove implements Callable<Integer> {

        @Parameters
        String name;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteSkillSource(name);
            return 0;
        }
    }

    private static void show(JsonNode source) {
        String branch = source.path("branch").asString();
        print(source.path("name").asString() + ": " + source.path("url").asString() + (branch.isEmpty() ? "" : " (" + branch + ")")
                + ", commit " + source.path("gitCommit").asString().substring(0, 10));
        source.path("skills").forEach(skill -> print("  " + skill.asString()));
        source.path("leftOut").forEach(each ->
                print("  left out: " + each.path("path").asString() + ": " + each.path("reason").asString()));
        source.path("gone").forEach(each -> print("  no longer there, but still ticked: " + each.asString()));
    }

    private static void print(String line) {
        System.out.println(LogPrinter.withoutControlCharacters(line));
    }
}
