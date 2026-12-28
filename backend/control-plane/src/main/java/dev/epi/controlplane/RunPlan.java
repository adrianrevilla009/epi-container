package dev.epi.controlplane;

import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfig;
import dev.epi.schema.EpiConfigParser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Everything needed to carry out a run, checked against the limits of this installation. */
record RunPlan(
        String image,
        EpiConfig.Resources resources,
        List<EpiConfig.Step> steps,
        Map<String, String> environment,
        List<String> keepFiles,
        List<String> warnings) {

    static RunPlan create(
            Map<String, String> files, String workflowName, Map<String, String> inputs, EpiConfigParser parser,
            EpiProperties.Limits limits) {
        String epiYaml = files.get(EpiConfigParser.FILE);
        String devContainerJson = files.get(DevContainer.FILE);
        if (epiYaml == null || devContainerJson == null) {
            throw new BadRequestException("The project has no " + (epiYaml == null ? EpiConfigParser.FILE : DevContainer.FILE));
        }
        EpiConfig config = parser.parse(epiYaml);
        DevContainer container = DevContainer.parse(devContainerJson);

        EpiConfig.Workflow workflow = config.workflows().get(workflowName);
        if (workflow == null) {
            throw new BadRequestException("There is no workflow '" + workflowName + "'. This project has: "
                    + String.join(", ", config.workflows().keySet().stream().sorted().toList()));
        }
        checkSupported(config, workflow);
        checkLimits(config.resources(), limits);
        return new RunPlan(container.image(), config.resources(), workflow.steps(),
                environment(workflow, inputs), workflow.keep().files(), container.warnings());
    }

    /** Valid settings that this version can't carry out are refused, so that nothing is skipped silently. */
    private static void checkSupported(EpiConfig config, EpiConfig.Workflow workflow) {
        List<String> missing = new ArrayList<>();
        if (workflow.steps().stream().anyMatch(step -> step.agentSpec() != null)) {
            missing.add("'agent' steps");
        }
        if (workflow.keep().branch() != null) {
            missing.add("'keep.branch'");
        }
        if (config.hooks().afterStart() != null || config.hooks().beforeCollect() != null) {
            missing.add("'hooks'");
        }
        if (!config.requests().network().isEmpty() || !config.requests().secrets().isEmpty()) {
            missing.add("'requests' (containers have no network yet)");
        }
        if (config.resources().idlePause() != null) {
            missing.add("'resources.idle_pause'");
        }
        if (!missing.isEmpty()) {
            throw new BadRequestException("Not supported yet: " + String.join(", ", missing));
        }
    }

    private static void checkLimits(EpiConfig.Resources wanted, EpiProperties.Limits limits) {
        if (wanted.cpu() > limits.maxCpu()) {
            throw new BadRequestException("resources.cpu is " + wanted.cpu() + ", but the limit is " + limits.maxCpu());
        }
        if (wanted.memoryBytes() > limits.maxMemory().toBytes()) {
            throw new BadRequestException("resources.memory is more than the limit of "
                    + limits.maxMemory().toMegabytes() + " MB");
        }
        if (wanted.maxDuration().compareTo(limits.maxDuration()) > 0) {
            throw new BadRequestException("resources.max_duration is more than the limit of "
                    + limits.maxDuration().toMinutes() + " minutes");
        }
    }

    /** Inputs reach commands as variables, never as part of the command text, so they can't change the command. */
    private static Map<String, String> environment(EpiConfig.Workflow workflow, Map<String, String> inputs) {
        Set<String> missing = new HashSet<>(workflow.inputs());
        missing.removeAll(inputs.keySet());
        Set<String> unknown = new HashSet<>(inputs.keySet());
        unknown.removeAll(workflow.inputs());
        if (!missing.isEmpty() || !unknown.isEmpty()) {
            throw new BadRequestException(missing.isEmpty()
                    ? "Unknown inputs: " + String.join(", ", unknown)
                    : "Missing inputs: " + String.join(", ", missing));
        }
        Map<String, String> environment = new TreeMap<>();
        inputs.forEach((name, value) -> environment.put("EPI_INPUT_" + name.toUpperCase(Locale.ROOT), value));
        return environment;
    }

    Duration timeoutOf(EpiConfig.Step step) {
        return step.timeout() == null ? resources.maxDuration() : step.timeout();
    }
}
