package dev.epi.controlplane;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("epi")
public record EpiProperties(
        Path tokenFile, Path secretsFile, Path savedDirectory, Duration cleanupInterval, Limits limits, Gateway gateway,
        Map<String, Price> prices, Aws aws) {

    /** In US dollars, for one CPU or one GB of memory for one hour. */
    public record Price(BigDecimal cpuHour, BigDecimal gbHour) {}

    /**
     * What any project may use at most, whatever its wrapper asks for.
     *
     * @param monthlySpend in US dollars. No run starts once this month's estimated costs reach it. Null for no limit
     * @param keepPaused how long a container may be paused in total before its run is saved instead
     * @param keepSaved how long a saved run waits for a person before it ends
     */
    public record Limits(
            int maxRunning,
            BigDecimal monthlySpend,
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
     * What infra/aws creates. Null if Epi does not use AWS.
     *
     * @param gatewayConnector null if the gateway is not on AWS. Projects there can't request anything then
     */
    public record Aws(String region, String bucket, String buildRole, String closedConnector, String gatewayConnector,
            @DefaultValue("ARM_64") String architecture) {}

    /**
     * @param enabled if not, projects can't request anything outside their container
     * @param internalPort where the gateway reaches the backend
     * @param certificateFile the outbound proxy's certificate authority
     * @param extraCertificatesFile more authorities for containers to trust, such as a company's own; need not exist
     * @param proxyContainer the Docker container of the outbound proxy
     * @param proxyAddress the outbound proxy, as host and port, as a run's container sees it; see {@link TaskAddress}
     * @param aiContainer the Docker container of the AI route
     * @param aiAddress the AI route, as host and port, as a run's container sees it
     * @param hostAddress the person's computer as Epi's own containers see it. Empty if they run elsewhere
     */
    public record Gateway(
            boolean enabled,
            int internalPort,
            Path certificateFile,
            Path extraCertificatesFile,
            String proxyContainer,
            String proxyAddress,
            String aiContainer,
            String aiAddress,
            String hostAddress) {}
}
