package dev.epi.cli;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

@Command(name = "skills", description = "Show the skills that the AI programs in a workspace can get.",
        mixinStandardHelpOptions = true)
final class SkillsCommand implements Callable<Integer> {

    @Parameters(arity = "0..*", paramLabel = "<word>", description = "Shows only those that have all of these words.")
    List<String> words = List.of();

    @Override
    public Integer call() throws Exception {
        String group = "";
        for (JsonNode skill : Backend.connect().skills()) {
            String text = String.join(" ", skill.path("name").asString(), skill.path("group").asString(),
                    skill.path("description").asString(), skill.path("source").asString()).toLowerCase(Locale.ROOT);
            if (!words.stream().allMatch(word -> text.contains(word.toLowerCase(Locale.ROOT)))) {
                continue;
            }
            if (!skill.path("group").asString().equals(group)) {
                System.out.println((group.isEmpty() ? "" : "\n") + skill.path("group").asString());
                group = skill.path("group").asString();
            }
            System.out.printf("  %-32s  %s%n", skill.path("name").asString(),
                    LogPrinter.withoutControlCharacters(skill.path("description").asString()));
            if (!skill.path("note").isNull()) {
                System.out.printf("  %-32s  (%s)%n", "", skill.path("note").asString());
            }
        }
        if (group.isEmpty()) {
            System.out.println("No skill has these words. All of them: epi skills");
            return 1;
        }
        System.out.println("\nGive some to a workspace: epi workspace create <name> <address> --skills java-junit,find-bugs");
        return 0;
    }
}
