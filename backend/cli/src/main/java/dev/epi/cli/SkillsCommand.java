package dev.epi.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import tools.jackson.databind.JsonNode;

@Command(name = "skills", description = "Show the public skills that the AI programs in a workspace can get.",
        mixinStandardHelpOptions = true)
final class SkillsCommand implements Callable<Integer> {

    @Override
    public Integer call() throws Exception {
        String group = "";
        for (JsonNode skill : Backend.connect().skills()) {
            if (!skill.path("group").asString().equals(group)) {
                System.out.println((group.isEmpty() ? "" : "\n") + skill.path("group").asString());
                group = skill.path("group").asString();
            }
            System.out.printf("  %-32s  %s%n", skill.path("name").asString(), skill.path("description").asString());
            if (!skill.path("note").isNull()) {
                System.out.printf("  %-32s  (%s)%n", "", skill.path("note").asString());
            }
        }
        System.out.println("\nGive some to a workspace: epi workspace create <name> <address> --skills java-junit,find-bugs");
        return 0;
    }
}
