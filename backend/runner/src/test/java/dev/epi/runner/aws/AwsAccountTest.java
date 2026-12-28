package dev.epi.runner.aws;

import static org.assertj.core.api.Assertions.assertThat;

import dev.epi.runner.Runner;
import dev.epi.runner.RunnerContract;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.Architecture;
import software.amazon.awssdk.services.s3.S3Client;

/** The AWS runner in a real account, which costs a little. It needs the variables that bin/epi-aws writes. */
@EnabledIfEnvironmentVariable(named = "EPI_AWS_BUCKET", matches = ".+")
class AwsAccountTest extends RunnerContract {

    private static AwsRunner runner;

    @BeforeAll
    static void start() {
        Map<String, String> env = System.getenv();
        Region region = Region.of(env.get("EPI_AWS_REGION"));
        var http = UrlConnectionHttpClient.create();
        runner = new AwsRunner(
                LambdaMicrovmsClient.builder().region(region).httpClient(http).build(),
                S3Client.builder().region(region).httpClient(http).build(),
                CloudWatchLogsClient.builder().region(region).httpClient(http).build(),
                new AwsSettings(region.id(), Architecture.ARM_64, env.get("EPI_AWS_BUCKET"), env.get("EPI_AWS_BUILDROLE"),
                        env.get("EPI_AWS_CLOSEDCONNECTOR"), null, Duration.ofSeconds(1)),
                UUID.randomUUID());
    }

    @Override
    protected Runner runner() {
        return runner;
    }

    @Override
    protected String image() {
        return "public.ecr.aws/docker/library/alpine:3.22";
    }

    @Test
    void reachesNeitherAwsNorItsNameServers() {
        String container = create(LIFETIME);
        for (String address : new String[] {"169.254.169.254", "169.254.170.2", "10.77.0.2", "s3.us-east-1.amazonaws.com"}) {
            assertThat(sh(container, "wget -T 3 -q -O- http://" + address).result().succeeded()).as(address).isFalse();
        }
        for (String server : new String[] {"169.254.169.253", "10.77.0.2", "8.8.8.8"}) {
            assertThat(sh(container, "timeout 5 nslookup example.com " + server).result().succeeded()).as(server).isFalse();
        }
    }

    /** AWS pauses idle containers, and must not take a silent command for idleness. */
    @Test
    @Tag("slow")
    void finishesALongSilentCommand() {
        String container = create(Duration.ofMinutes(40));
        assertThat(sh(container, "sleep 1800; echo done", Map.of(), Duration.ofMinutes(35)).stdout()).isEqualTo("done\n");
    }
}
