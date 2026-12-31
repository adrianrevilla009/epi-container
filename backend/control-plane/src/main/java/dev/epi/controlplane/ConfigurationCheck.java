package dev.epi.controlplane;

import dev.epi.schema.DevContainer;
import dev.epi.schema.EpiConfig;
import dev.epi.schema.EpiConfigParser;
import dev.epi.schema.InvalidConfigException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads a repository's files and says everything that is wrong with them at once, without starting anything. */
@Component
class ConfigurationCheck {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String MCP = ".mcp.json";
    /** Where Claude Code and OpenCode look for a project's own skills. */
    private static final List<String> SKILL_FOLDERS =
            List.of(".claude/skills/", ".agents/skills/", ".opencode/skills/", ".opencode/skill/");
    private static final String CLAUDE = ".claude/settings.json";

    /**
     * @param problems a workspace or a run could not start with these
     * @param warnings what may not work as expected
     * @param requests what a person will be asked to approve
     */
    record Result(String commit, List<String> problems, List<String> warnings, List<String> requests, List<String> workflows) {}

    private final EpiConfigParser parser;
    private final EpiProperties.Limits limits;
    private final Gateway gateway;
    private final Models models;
    private final Tools tools;

    ConfigurationCheck(EpiConfigParser parser, EpiProperties properties, Gateway gateway, Models models, Tools tools) {
        this.parser = parser;
        this.limits = properties.limits();
        this.gateway = gateway;
        this.models = models;
        this.tools = tools;
    }

    /**
     * @param localOnly whether the machine will use only the person's own models
     * @param skills what the person ticked, as {@code ticked} for the tools
     */
    Result check(String commit, Path project, boolean localOnly, List<String> skills, List<String> ticked) {
        List<String> problems = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, String> files = ProjectArchive.read(project, Set.of(EpiConfigParser.FILE, DevContainer.FILE, MCP, CLAUDE));

        if (files.containsKey(DevContainer.FILE)) {
            attempt(problems, () -> {
                DevContainer container = DevContainer.parse(files.get(DevContainer.FILE));
                warnings.addAll(container.warnings());
                RunPlan.checkBuild(container, project);
            });
        } else {
            problems.add("The project has no " + DevContainer.FILE);
        }
        var config = new EpiConfig[] {parser.parse("version: 1")};
        if (files.containsKey(EpiConfigParser.FILE)) {
            attempt(problems, () -> config[0] = parser.parse(files.get(EpiConfigParser.FILE)));
        }
        attempt(problems, () -> RunPlan.checkLimits(config[0].resources(), limits));
        config[0].workflows().forEach((name, workflow) -> {
            attempt(problems, () -> RunPlan.checkBranch(workflow));
        });
        problems.addAll(missingSpecs(config[0], project));
        // With what the ticks add, which needs no approval.
        EpiConfig.Requests requests = tools.add(config[0].requests(), ticked);
        config[0].models().forEach(model -> attempt(problems, () -> models.checkedChoice(model)));
        // Only warnings, because a workspace can have a secret of its own.
        warnings.addAll(gateway.whatIsMissing(requests, null, localOnly));
        warnings.addAll(aboutSkills(skills, requests, project));
        for (String name : List.of(MCP, CLAUDE)) {
            if (files.containsKey(name)) {
                try {
                    JsonNode json = JSON.readTree(files.get(name));
                    if (name.equals(MCP)) {
                        warnings.addAll(unreachable(json, requests));
                    }
                } catch (JacksonException e) {
                    problems.add(name + ": not valid JSON: " + e.getOriginalMessage());
                }
            }
        }
        return new Result(commit, problems, warnings, config[0].requests().describe(),
                config[0].workflows().keySet().stream().sorted().toList());
    }

    private static void attempt(List<String> problems, Runnable check) {
        try {
            check.run();
        } catch (InvalidConfigException e) {
            e.problems().forEach(problem -> problems.add(e.file() + ": " + problem));
        } catch (BadRequestException e) {
            problems.add(e.getMessage());
        }
    }

    private static List<String> missingSpecs(EpiConfig config, Path project) {
        // As the step writes it, by its plain path in the project.
        Set<String> specs = new HashSet<>();
        config.workflows().values().forEach(workflow -> workflow.steps().stream()
                .filter(step -> step.agent() != null)
                .forEach(step -> specs.add(Path.of(step.agent().spec()).normalize().toString())));
        if (specs.isEmpty()) {
            return List.of();
        }
        specs.removeAll(ProjectArchive.read(project, Set.copyOf(specs)).keySet());
        return specs.stream().sorted().map(spec -> "An 'agent' step works on " + spec + ", which does not exist").toList();
    }

    private static List<String> aboutSkills(List<String> skills, EpiConfig.Requests requests, Path project) {
        if (skills.isEmpty()) {
            return List.of();
        }
        List<String> warnings = new ArrayList<>();
        if (!requests.ai()) {
            warnings.add("Skills are ticked, but the project does not ask for the AI, so nothing uses them");
        }
        Set<String> places = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (String skill : skills) {
            String name = Skills.withoutSource(skill);
            if (!names.add(name)) {
                warnings.add("Two ticked skills have the name " + name + ". OpenCode then uses only one of them, and Claude Code offers both");
            }
            SKILL_FOLDERS.forEach(folder -> places.add(folder + name + "/SKILL.md"));
        }
        ProjectArchive.read(project, places).keySet().stream().sorted().forEach(file -> warnings.add(
                "The project has a skill of its own with the name of a ticked one: " + file
                        + ". OpenCode then uses only the ticked one, and Claude Code offers both"));
        return warnings;
    }

    /** MCP servers on the internet whose host the project does not ask for. */
    private static List<String> unreachable(JsonNode mcp, EpiConfig.Requests requests) {
        Set<String> allowed = new HashSet<>(requests.network());
        requests.secrets().forEach(secret -> allowed.add(secret.host()));
        List<String> warnings = new ArrayList<>();
        mcp.path("mcpServers").forEachEntry((name, server) -> {
            String host;
            try {
                host = URI.create(server.path("url").asString("")).getHost();
            } catch (IllegalArgumentException hasAVariable) {
                return;
            }
            if (host != null && !allowed.contains(host) && !host.equals("localhost") && !host.startsWith("127.")) {
                warnings.add("The MCP server '" + name + "' in " + MCP + " is on " + host
                        + ", which is not in 'requests', so it can't be reached");
            }
        });
        return warnings;
    }
}
