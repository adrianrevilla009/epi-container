package dev.epi.runner.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.epi.runner.ContainerSpec;
import dev.epi.runner.Runner;
import dev.epi.runner.RunnerContract;
import dev.epi.runner.RunnerException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambdamicrovms.model.Architecture;

/** The AWS runner with {@link StandInForAws}. {@code AwsAccountTest} does the same with the real one. */
class AwsRunnerTest extends RunnerContract {

    private static StandInForAws aws;
    private static AwsRunner runner;

    @BeforeAll
    static void start() {
        aws = new StandInForAws();
        runner = runnerFor(UUID.randomUUID());
    }

    private static AwsRunner runnerFor(UUID installation) {
        var architecture = System.getProperty("os.arch").equals("aarch64") ? Architecture.ARM_64 : Architecture.X86_64;
        var settings = new AwsSettings("test", architecture, "bucket", "role", "closed", null, Duration.ofMillis(100));
        return new AwsRunner(aws.lambda, aws.s3, aws.logs, settings, installation);
    }

    @AfterAll
    static void stop() {
        aws.close();
    }

    @Override
    protected Runner runner() {
        return runner;
    }

    @Override
    protected String image() {
        return "alpine:3.22";
    }

    @Test
    void leavesTheContainersOfAnotherInstallationAlone() {
        create(LIFETIME);
        assertThat(runnerFor(UUID.randomUUID()).list()).isEmpty();
    }

    @Test
    void acceptsNoSecondSetup() {
        String container = create(LIFETIME);
        assertThat(sh(container, "wget -q -O- --header 'Content-Type: application/json' --post-data '{}' http://127.0.0.1:7070/v1/setup")
                .result().succeeded()).isFalse();
    }

    @Test
    void repeatsWhatGotNoAnswer() {
        aws.loseNextAnswer.set(true);
        String container = create(LIFETIME);
        assertThat(aws.loseNextAnswer).isFalse();
        aws.loseNextAnswer.set(true);
        assertThat(sh(container, "echo x >> count; cat count").stdout()).isEqualTo("x\n");
        assertThat(aws.loseNextAnswer).isFalse();
    }

    @Test
    void refusesAGatewayThatDoesNotExist() {
        assertThatThrownBy(() -> runner.create(
                new ContainerSpec(UUID.randomUUID(), image(), 1, 1, LIFETIME, true, Map.of(), Map.of())))
                .isInstanceOf(RunnerException.class).hasMessageContaining("no gateway on AWS");
    }

    @Test
    void choosesTheSmallestSizeThatFits() {
        assertThat(AwsRunner.sizeFor(1, 256L << 20)).isEqualTo(512);
        assertThat(AwsRunner.sizeFor(1.5, 256L << 20)).isEqualTo(1024);
        assertThat(AwsRunner.sizeFor(1, 8L << 30)).isEqualTo(2048);
        assertThat(AwsRunner.sizeFor(16, 32L << 30)).isEqualTo(8192);
        assertThatThrownBy(() -> AwsRunner.sizeFor(17, 1)).isInstanceOf(RunnerException.class);
    }

    @Test
    void givesArgumentsNewDefaults() {
        assertThat(ImageSource.withArgument("FROM a\nARG X\n  arg X=old\nARG XY=1\nRUN echo ARG X", "X", "a \"$b\\"))
                .isEqualTo("FROM a\nARG X=\"a \\\"\\$b\\\\\"\nARG X=\"a \\\"\\$b\\\\\"\nARG XY=1\nRUN echo ARG X");
    }
}
