package dev.epi.controlplane;

import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfig;
import dev.epi.schema.EpiConfigParser;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Everything needed to carry out a run, checked against the limits of this installation.
 *
 * @param setup prepares the container; the steps only start if all of it succeeds
 * @param beforeCollect runs even if a step failed; can be null. A workspace's runs before its machine stops
 * @param root whether the machine has root and Docker
 * @param ai which model the AI programs start with; a step can name another one
 * @param tools what a person ticked, for a workspace
 * @param branch what the run's changes should be called, where {@code *} stands for the run; or null
 */
record RunPlan(
        DevContainer container,
        EpiConfig.Resources resources,
        List<Task> setup,
        List<Task> steps,
        Task beforeCollect,
        Map<String, String> environment,
        List<String> keepFiles,
        String branch,
        EpiConfig.Requests requests,
        boolean root,
        Gateway.Ai ai,
        List<Tools.Installed> tools) {

    /**
     * Starts Docker in a machine that has it. The first part is what Docker's own image does, so that
     * containers can be limited on newer kernels. The socket belongs to the machine's user.
     */
    private static final String START_DOCKER = """
            sudo sh -c 'if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
              mkdir -p /sys/fs/cgroup/init
              xargs -rn1 </sys/fs/cgroup/cgroup.procs >/sys/fs/cgroup/init/cgroup.procs 2>/dev/null
              sed -e "s/ / +/g" -e "s/^/+/" </sys/fs/cgroup/cgroup.controllers >/sys/fs/cgroup/cgroup.subtree_control
            fi
            nohup dockerd --group 10001 >/var/log/dockerd.log 2>&1 &'
            for i in $(seq 60); do docker info >/dev/null 2>&1 && exit 0; sleep 1; done
            sudo tail -n 20 /var/log/dockerd.log
            exit 1""";

    private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*([./][A-Za-z0-9*_-]+)*");
    /**
     * Docker itself carries out ADD, outside the closed network. In the middle of a longer command
     * the word is refused too, which is better than missing one.
     */
    private static final Pattern ADD = Pattern.compile("(?im)^\\s*(ONBUILD\\s+)?ADD\\s");

    /** The plan for a machine that a person works in: the image and its setup, without steps. */
    static RunPlan workspace(Path archive, EpiConfigParser parser, EpiProperties.Limits limits, boolean root,
            Gateway.Ai ai) {
        Map<String, String> files = ProjectArchive.read(archive, Set.of(EpiConfigParser.FILE, DevContainer.FILE));
        if (!files.containsKey(DevContainer.FILE)) {
            throw new BadRequestException("The project has no " + DevContainer.FILE);
        }
        // A project that asks for nothing special needs no file of Epi's.
        EpiConfig config = parser.parse(files.getOrDefault(EpiConfigParser.FILE, "version: 1"));
        DevContainer container = DevContainer.parse(files.get(DevContainer.FILE));
        checkBuild(container, archive);
        checkLimits(config.resources(), limits);
        List<Task> setup = setup(config, container, limits);
        if (root) {
            setup.addFirst(Task.shell("docker", START_DOCKER, limits.maxHookDuration()));
        }
        Task preDestroy = config.hooks().preDestroy() == null ? null
                : Task.shell("pre_destroy", config.hooks().preDestroy(), limits.maxHookDuration());
        return new RunPlan(container, config.resources(), setup, List.of(), preDestroy,
                new TreeMap<>(container.environment()), List.of(), null, config.requests(), root, ai, List.of());
    }

    RunPlan withTools(List<Tools.Installed> added, EpiConfig.Requests changed) {
        return new RunPlan(container, resources, setup, steps, beforeCollect, environment, keepFiles, branch, changed, root, ai,
                added);
    }

    RunPlan withAi(Gateway.Ai changed) {
        return new RunPlan(container, resources, setup, steps, beforeCollect, environment, keepFiles, branch, requests, root,
                changed, tools);
    }

    /** The model of each step that names one. */
    List<String> models() {
        return steps.stream().filter(step -> step.agent() != null && step.agent().model() != null)
                .map(step -> step.agent().model()).toList();
    }

    /** Whether there are AI steps, and each of them names a model. */
    boolean everyAgentNamesAModel() {
        long agents = steps.stream().filter(step -> step.agent() != null).count();
        return agents > 0 && agents == models().size();
    }

    RunPlan withEnvironment(Map<String, String> added) {
        var all = new TreeMap<>(environment);
        all.putAll(added);
        return new RunPlan(container, resources, setup, steps, beforeCollect, all, keepFiles, branch, requests, root, ai, tools);
    }

    private static List<Task> setup(EpiConfig config, DevContainer container, EpiProperties.Limits limits) {
        Duration hookTimeout = limits.maxHookDuration();
        List<Task> setup = new ArrayList<>();
        if (config.hooks().preInit() != null) {
            // Once for each project folder. What it made there, such as clones, is kept with the folder.
            setup.add(Task.shell("pre_init", "[ -e .git/epi-initialized ] && exit 0\n(\n" + config.hooks().preInit()
                    + "\n) && { [ ! -d .git ] || touch .git/epi-initialized; }", hookTimeout));
        }
        if (config.hooks().preConfigure() != null) {
            setup.add(Task.shell("pre_configure", config.hooks().preConfigure(), hookTimeout));
        }
        container.setup().forEach(part -> setup.add(new Task(part.name(), part.command(), hookTimeout, null, null)));
        if (config.hooks().afterStart() != null) {
            setup.add(Task.shell("after_start", config.hooks().afterStart(), hookTimeout));
        }
        return setup;
    }

    static EpiConfig read(Path archive, EpiConfigParser parser) {
        return parser.parse(files(archive).get(EpiConfigParser.FILE));
    }

    private static Map<String, String> files(Path archive) {
        Set<String> wanted = Set.of(EpiConfigParser.FILE, DevContainer.FILE);
        Map<String, String> files = ProjectArchive.read(archive, wanted);
        wanted.stream().filter(name -> !files.containsKey(name)).sorted().findFirst().ifPresent(name -> {
            throw new BadRequestException("The project has no " + name);
        });
        return files;
    }

    static RunPlan create(
            Path archive, String workflowName, Map<String, String> inputs, EpiConfigParser parser,
            EpiProperties.Limits limits) {
        Map<String, String> files = files(archive);
        EpiConfig config = parser.parse(files.get(EpiConfigParser.FILE));
        DevContainer container = DevContainer.parse(files.get(DevContainer.FILE));
        checkBuild(container, archive);

        EpiConfig.Workflow workflow = config.workflows().get(workflowName);
        if (workflow == null) {
            throw new BadRequestException("There is no workflow '" + workflowName + "'. This project has: "
                    + String.join(", ", config.workflows().keySet().stream().sorted().toList()));
        }
        checkLimits(config.resources(), limits);
        checkBranch(workflow);

        Duration hookTimeout = limits.maxHookDuration();
        List<Task> setup = setup(config, container, limits);
        Task beforeCollect = config.hooks().beforeCollect() == null ? null
                : Task.shell("before_collect", config.hooks().beforeCollect(), hookTimeout);
        return new RunPlan(container, config.resources(), setup,
                workflow.steps().stream().map(step -> Task.of(step, inputs)).toList(), beforeCollect,
                environment(container, workflow, inputs), workflow.keep().files(), workflow.keep().branch(), config.requests(), false,
                new Gateway.Ai("", false), List.of());
    }

    static void checkBranch(EpiConfig.Workflow workflow) {
        String branch = workflow.keep().branch();
        if (branch != null && !BRANCH.matcher(branch).matches()) {
            throw new BadRequestException("keep.branch: '" + branch + "' can't be a branch name");
        }
    }

    static void checkBuild(DevContainer container, Path archive) {
        DevContainer.Build build = container.build();
        if (build == null) {
            return;
        }
        String file = Path.of(build.context()).resolve(build.dockerfile()).toString();
        String content = ProjectArchive.read(archive, Set.of(file)).get(file);
        if (content == null) {
            throw new BadRequestException("The project has no " + file);
        }
        if (ADD.matcher(content).find()) {
            throw new BadRequestException(file + ": ADD is not allowed, because it could reach hosts that you did not"
                    + " approve. Use COPY for files, and RUN for downloads");
        }
    }

    /** The name for this run's branch, or null if it keeps none. */
    String branchFor(UUID run, String workflow) {
        return branch == null ? null : branch.replace("*", workflow + "-" + run.toString().substring(0, 8));
    }

    static void checkLimits(EpiConfig.Resources wanted, EpiProperties.Limits limits) {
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
    private static Map<String, String> environment(
            DevContainer container, EpiConfig.Workflow workflow, Map<String, String> inputs) {
        Set<String> missing = new HashSet<>(workflow.inputs());
        missing.removeAll(inputs.keySet());
        Set<String> unknown = new HashSet<>(inputs.keySet());
        unknown.removeAll(workflow.inputs());
        if (!missing.isEmpty() || !unknown.isEmpty()) {
            throw new BadRequestException(missing.isEmpty()
                    ? "Unknown inputs: " + String.join(", ", unknown)
                    : "Missing inputs: " + String.join(", ", missing));
        }
        Map<String, String> environment = new TreeMap<>(container.environment());
        inputs.forEach((name, value) -> environment.put("EPI_INPUT_" + name.toUpperCase(Locale.ROOT), value));
        return environment;
    }
}
