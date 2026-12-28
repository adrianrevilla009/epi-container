package dev.epi.runner;

import java.time.Duration;
import java.util.UUID;

/**
 * @param maxLifetime after this long the container ends by itself, even if the backend is gone
 * @param certificates the certificate authorities that the container should trust, as PEM text, if
 *     it may reach the gateway; null if it gets no network at all
 */
public record ContainerSpec(
        UUID runId, String image, double cpu, long memoryBytes, Duration maxLifetime, String certificates) {

    /** Where a container finds its {@link #certificates}. */
    public static final String CERTIFICATES_FILE = "/epi/certificates.pem";

    public boolean usesGateway() {
        return certificates != null;
    }
}
