package dev.epi.runner.aws;

import java.time.Duration;
import software.amazon.awssdk.services.lambdamicrovms.model.Architecture;

/**
 * What infra/aws/network.yaml creates, as its outputs name it.
 *
 * @param architecture ARM_64 is AWS's default. X86_64 is for projects whose images don't exist for ARM
 * @param bucket holds the files for images, and which container belongs to which run
 * @param buildRole what AWS uses to read the bucket and to write build logs
 * @param closedConnector a network that reaches nothing
 * @param gatewayConnector a network that reaches only the gateway; null if there is none
 * @param pollInterval how often to ask AWS whether something is ready
 */
public record AwsSettings(
        String region, Architecture architecture, String bucket, String buildRole, String closedConnector, String gatewayConnector,
        Duration pollInterval) {}
