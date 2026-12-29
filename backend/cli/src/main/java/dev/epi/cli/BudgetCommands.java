package dev.epi.cli;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/** What may be spent in a month, for everything or for one workspace. */
final class BudgetCommands {

    private BudgetCommands() {}

    @Command(name = "budget", description = "Monthly budgets, with alerts at 50, 80 and 100%.",
            subcommands = {Set.class, ListAll.class, Remove.class, Test.class}, mixinStandardHelpOptions = true)
    static final class Budget {}

    @Command(name = "set", description = "Add or replace a budget.", mixinStandardHelpOptions = true)
    static final class Set implements Callable<Integer> {

        @Parameters(description = "US dollars a month.")
        BigDecimal dollars;

        @Option(names = "--workspace", description = "Only for this workspace. Otherwise for everything.")
        String workspace;

        @Option(names = "--stop", description = "Once it is used up, start nothing new and refuse paid AI requests.")
        boolean stop;

        @Override
        public Integer call() throws Exception {
            Backend.connect().putBudget(workspace, dollars, stop);
            return 0;
        }
    }

    @Command(name = "list", description = "Show your budgets, what is used, and the newest alerts.", mixinStandardHelpOptions = true)
    static final class ListAll implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            Backend backend = Backend.connect();
            System.out.printf("%-20s  %10s  %10s  %5s  %s%n", "FOR", "BUDGET", "USED", "", "AT 100%");
            for (JsonNode each : backend.budgets()) {
                System.out.printf("%-20s  %10s  %10s  %4d%%  %s%n",
                        each.path("fixed").asBoolean() ? "EPI_MONTHLY_SPEND" : each.path("workspace").asString("everything"),
                        dollars(each.path("dollars")), dollars(each.path("spent")), each.path("percent").asInt(),
                        each.path("fixed").asBoolean() ? "nothing new starts" : each.path("stops").asBoolean() ? "stops" : "only alerts");
            }
            JsonNode alerts = backend.alerts();
            if (!alerts.isEmpty()) {
                System.out.println("\nAlerts:");
            }
            for (JsonNode alert : alerts) {
                String problem = alert.path("problem").asString("");
                System.out.println("  " + alert.path("at").asString().substring(0, 10) + "  " + alert.path("text").asString()
                        + (problem.isEmpty() ? "" : " (not sent: " + problem + ")"));
            }
            return 0;
        }

        private static String dollars(JsonNode amount) {
            return "$" + amount.decimalValue().setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
    }

    @Command(name = "remove", description = "Remove a budget.", mixinStandardHelpOptions = true)
    static final class Remove implements Callable<Integer> {

        @Option(names = "--workspace", description = "The one of this workspace. Otherwise the one for everything.")
        String workspace;

        @Override
        public Integer call() throws Exception {
            Backend.connect().deleteBudget(workspace);
            return 0;
        }
    }

    @Command(name = "test", description = "Send a test alert to the address in the secret EPI_ALERT_WEBHOOK.",
            mixinStandardHelpOptions = true)
    static final class Test implements Callable<Integer> {

        @Override
        public Integer call() throws Exception {
            Backend.connect().testAlert();
            System.out.println("Sent");
            return 0;
        }
    }
}
