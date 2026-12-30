package dev.epi.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import tools.jackson.databind.JsonNode;

@Command(name = "tools", description = "Show the programs that Epi can install in a workspace, and what each may reach.",
        mixinStandardHelpOptions = true)
final class ToolsCommand implements Callable<Integer> {

    @Override
    public Integer call() throws Exception {
        for (JsonNode tool : Backend.connect().tools()) {
            String name = tool.path("name").asString();
            List<String> names = new ArrayList<>();
            List<String> exact = new ArrayList<>();
            for (JsonNode version : tool.path("versions")) {
                names.add(version.path("name").asString().isEmpty() ? name : name + ":" + version.path("name").asString());
                exact.add(version.path("exact").asString());
            }
            System.out.println(String.join(", ", names));
            print(tool.path("description").asString() + " (" + String.join("; ", exact) + ")");
            if (!tool.path("note").isNull()) {
                print(tool.path("note").asString());
            }
            for (JsonNode secret : tool.path("secrets")) {
                print("Needs the secret " + secret.path("name").asString() + ", only for "
                        + String.join(", ", WorkspaceCommands.texts(secret.path("hosts"))));
            }
            if (tool.path("ai").asBoolean()) {
                print("Uses the AI, paid with your key, or one of your own models");
            }
            print("Reaches " + String.join(", ", WorkspaceCommands.texts(tool.path("hosts"))));
        }
        System.out.println("\nInstall some in a workspace: epi workspace create <name> <address> --tools github,java:21");
        return 0;
    }

    private static void print(String text) {
        System.out.println("  " + text.replace("`", ""));
    }
}
