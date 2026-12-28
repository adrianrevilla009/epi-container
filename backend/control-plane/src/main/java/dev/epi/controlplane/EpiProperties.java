package dev.epi.controlplane;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("epi")
public record EpiProperties(
        Path tokenFile, Path secretsFile, Duration cleanupInterval, Limits limits, Gateway gateway) {


    /** What any project may use at most, whatever its wrapper asks for. */
    public record Limits(
            int maxRunning,
            double maxCpu,
            DataSize maxMemory,
            Duration maxDuration,
            Duration maxHookDuration,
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
