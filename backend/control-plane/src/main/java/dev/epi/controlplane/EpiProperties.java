package dev.epi.controlplane;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("epi")
public record EpiProperties(
        Path tokenFile, Path secretsFile, Path savedDirectory, Duration cleanupInterval, Limits limits, Gateway gateway,
        Map<String, Price> prices) {

    /** In US dollars, for one CPU or one GB of memory for one hour. */
    public record Price(BigDecimal cpuHour, BigDecimal gbHour) {}

    /**
     * What any project may use at most, whatever its wrapper asks for.
     *
     * @param keepPaused how long a container may be paused in total before its run is saved instead
     * @param keepSaved how long a saved run waits for a person before it ends
     */
    public record Limits(
            int maxRunning,
            double maxCpu,
            DataSize maxMemory,
            Duration maxDuration,
            Duration maxHookDuration,
            Duration keepPaused,
            Duration keepSaved,
            DataSize maxSavedSize,
            DataSize maxResultSize,
            DataSize maxLogSize) {}

    /**
     * @param enabled if not, projects can't request anything outside their container
     * @param internalPort where the gateway reaches the backend
     * @param certificateFile the outbound proxy's certificate authority
     * @param extraCertificatesFile more authorities for containers to trust, such as a company's own; need not exist
     * @param proxyContainer the Docker container of the outbound proxy
     * @param proxyAddress the outbound proxy, as host and port, as a run's container sees it
     * @param aiContainer the Docker container of the AI route
     * @param aiAddress the AI route, as host and port, as a run's container sees it
     */
    public record Gateway(
            boolean enabled,
            int internalPort,
            Path certificateFile,
            Path extraCertificatesFile,
            String proxyContainer,
            String proxyAddress,
            String aiContainer,
            String aiAddress) {}
}
