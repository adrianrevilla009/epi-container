package dev.epi.controlplane;

import dev.epi.runner.docker.DockerRunner;
import dev.epi.schema.EpiConfigParser;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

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

    @Bean
    DockerRunner dockerRunner(RunStore store) {
        var runner = new DockerRunner(store.installationId());
        runner.checkEngine();
        return runner;
    }
}
