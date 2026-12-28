package dev.epi.runner;

import java.time.Duration;
import java.util.List;
import java.util.Map;

public record Command(List<String> arguments, Map<String, String> environment, Duration timeout) {

    public static Command shell(String script, Map<String, String> environment, Duration timeout) {
        return new Command(List.of("sh", "-c", script), environment, timeout);
    }
}
