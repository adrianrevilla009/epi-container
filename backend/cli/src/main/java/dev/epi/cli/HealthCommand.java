package dev.epi.cli;

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import tools.jackson.databind.JsonNode;

@Command(name = "health", description = "Show whether each part of Epi works. Ends with code 1 if one does not.",
        mixinStandardHelpOptions = true)
final class HealthCommand implements Callable<Integer> {

    @Override
    public Integer call() throws Exception {
        JsonNode report = Backend.connect().health();
        if (report.path("checkedAt").isNull()) {
            System.out.println("Epi has just started and did not look yet. Try again in a few seconds");
            return 1;
        }
        for (JsonNode part : report.path("parts")) {
            boolean ok = part.path("problem").isNull();
            System.out.printf("%-8s  %s%n", ok ? "OK" : "PROBLEM", part.path("title").asString());
            if (!ok) {
                System.out.println("          " + part.path("problem").asString() + " (since " + part.path("since").asString() + ")");
                System.out.println("          " + part.path("effect").asString());
            }
        }
        return report.path("ok").asBoolean() ? 0 : 1;
    }
}
