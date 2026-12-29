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

    ConfigurationCheck(EpiConfigParser parser, EpiProperties properties, Gateway gateway, Models models) {
        this.parser = parser;
        this.limits = properties.limits();
        this.gateway = gateway;
        this.models = models;
    }

    /** @param localOnly whether the machine will use only the person's own models */
    Result check(String commit, Path project, boolean localOnly) {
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
        EpiConfig.Requests requests = config[0].requests();
        config[0].models().forEach(model -> attempt(problems, () -> models.checkedChoice(model)));
        // Only warnings, because a workspace can have a secret of its own.
        warnings.addAll(gateway.whatIsMissing(requests, null, localOnly));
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
        return new Result(commit, problems, warnings, requests.describe(),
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
