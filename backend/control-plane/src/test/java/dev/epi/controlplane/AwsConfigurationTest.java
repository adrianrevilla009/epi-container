package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** What infra/aws and bin/epi-aws give to the backend. */
class AwsConfigurationTest {

    private static final Map<String, Object> WRITTEN = Map.of(
            "EPI_AWS_REGION", "us-east-1", "EPI_AWS_BUCKET", "files", "EPI_AWS_BUILDROLE", "role",
            "EPI_AWS_CLOSEDCONNECTOR", "closed");

    @Test
    void readsTheVariablesOfTheScript() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", WRITTEN));
        ConfigurationPropertySources.attach(environment);
        assertThat(Binder.get(environment).bind("epi.aws", EpiProperties.Aws.class).get())
                .isEqualTo(new EpiProperties.Aws("us-east-1", "files", "role", "closed", null, "ARM_64"));
        assertThat(environment.getProperty("epi.aws.bucket")).isEqualTo("files");
    }

    @Test
    void findsItsAddressInWhatAwsSays() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v4/1", exchange -> {
            byte[] answer = "{\"Name\":\"backend\",\"Networks\":[{\"NetworkMode\":\"awsvpc\",\"IPv4Addresses\":[\"10.78.0.9\"]}]}".getBytes();
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        try {
            assertThat(TaskAddress.own(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v4/1")))
                    .isEqualTo("10.78.0.9");
        } finally {
            server.stop(0);
        }
        assertThat(TaskAddress.complete("epi-proxy:8080")).isEqualTo("epi-proxy:8080");
    }

    @Test
    void readsSecretsWithoutAFile() {
        var secrets = new Secrets(null, "# comment\nNAME = a=${b}\r\nEMPTY=\n");
        assertThat(secrets.get("NAME", null)).isEqualTo("a=${b}");
        assertThatThrownBy(() -> secrets.get("EMPTY", null)).hasMessageContaining("Secrets Manager");
    }

    @Test
    void refusesAwsWithoutASpendingLimit() {
        var limits = new EpiProperties.Limits(1, null, 1, null, null, null, null, null, null, null, null);
        var properties = new EpiProperties(null, null, null, null, limits, null, null, null);
        assertThatThrownBy(() -> new ControlPlaneApplication().awsRunner(null, properties))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("monthly-spend");
    }
}
