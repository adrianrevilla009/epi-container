package dev.epi.controlplane;

import dev.epi.runner.aws.AwsRunner;
import dev.epi.runner.aws.AwsSettings;
import dev.epi.runner.docker.DockerRunner;
import dev.epi.schema.EpiConfigParser;
import java.time.Duration;
import java.util.Map;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.EnableScheduling;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.Architecture;
import software.amazon.awssdk.services.s3.S3Client;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ControlPlaneApplication {

    public static void main(String[] args) {
        SpringApplication.run(ControlPlaneApplication.class, args);
    }

    @Bean
    EpiConfigParser epiConfigParser() {
        return new EpiConfigParser();
    }

    /** An app in a preview may have an encoded "/" in its addresses. Epi's own API treats it like any other letter. */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> encodedSlashes() {
        return server -> server.addConnectorCustomizers(connector ->
                connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue()));
    }

    /** Not on AWS, where there is no Docker. */
    @Bean
    @ConditionalOnProperty(name = "epi.docker", havingValue = "true", matchIfMissing = true)
    @Order(0)
    DockerRunner dockerRunner(RunStore store, EpiProperties properties) {
        EpiProperties.Gateway gateway = properties.gateway();
        var runner = new DockerRunner(store.installationId(), gateway.enabled()
                ? Map.of(gateway.proxyContainer(), hostOf(gateway.proxyAddress()),
                        gateway.aiContainer(), hostOf(gateway.aiAddress()))
                : Map.of());
        runner.checkEngine();
        return runner;
    }

    /** The SDK finds the access key itself, in the usual environment variables. */
    @Bean
    @ConditionalOnProperty("epi.aws.bucket")
    @Order(1)
    AwsRunner awsRunner(RunStore store, EpiProperties properties) {
        if (properties.limits().monthlySpend() == null) {
            throw new IllegalStateException("Containers on AWS cost money, so set epi.limits.monthly-spend first");
        }
        EpiProperties.Aws aws = properties.aws();
        Region region = Region.of(aws.region());
        var http = UrlConnectionHttpClient.create();
        return new AwsRunner(
                LambdaMicrovmsClient.builder().region(region).httpClient(http).build(),
                S3Client.builder().region(region).httpClient(http).build(),
                CloudWatchLogsClient.builder().region(region).httpClient(http).build(),
                new AwsSettings(aws.region(), Architecture.valueOf(aws.architecture()), aws.bucket(), aws.buildRole(),
                        aws.closedConnector(), aws.gatewayConnector(), Duration.ofSeconds(1)),
                store.installationId());
    }

    private static String hostOf(String address) {
        return address.substring(0, address.indexOf(':'));
    }
}
