package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** The variables that bin/epi-aws writes are the ones that the backend reads. */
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
                .isEqualTo(new EpiProperties.Aws("us-east-1", "files", "role", "closed", "ARM_64"));
        assertThat(environment.getProperty("epi.aws.bucket")).isEqualTo("files");
    }

    @Test
    void refusesAwsWithoutASpendingLimit() {
        var limits = new EpiProperties.Limits(1, null, 1, null, null, null, null, null, null, null, null);
        var properties = new EpiProperties(null, null, null, null, limits, null, null, null);
        assertThatThrownBy(() -> new ControlPlaneApplication().awsRunner(null, properties))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("monthly-spend");
    }
}
