package dev.epi.controlplane;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("epi")
public record EpiProperties(Path tokenFile, Duration cleanupInterval, Limits limits) {

    /** What any project may use at most, whatever its wrapper asks for. */
    public record Limits(
            int maxRunning,
            double maxCpu,
            DataSize maxMemory,
            Duration maxDuration,
            DataSize maxResultSize,
            DataSize maxLogSize) {}
}
