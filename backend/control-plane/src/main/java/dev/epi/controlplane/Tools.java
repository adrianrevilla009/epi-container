package dev.epi.controlplane;

import dev.epi.schema.EpiConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Programs that a person can tick for a machine, so that the project's files don't have to install them. Each brings
 * the hosts and secrets that it needs. The list says where every file comes from, with its checksum, and
 * {@code tools/tools.py} brings it up to date.
 */
@Component
class Tools {

    private static final String FOLDER = "/tools/";

    /** @param hosts where the machine may use it */
    record Secret(String name, List<String> hosts) {}

    /** @param name what a person chooses, such as 21; empty if there is only one */
    record Version(String name, String exact) {}

    /** @param note what a person should know before they tick it; or null */
    record Tool(String name, String title, String group, String description, String note, boolean ai, List<String> hosts,
            List<Secret> secrets, List<Version> versions) {}

    private record File(String url, String sha256) {}

    /** @param folder where its content goes, in the tool's own */
    private record Part(String folder, File amd64, File arm64) {}

    private record ListedVersion(String name, String exact, List<Part> files) {}

    /**
     * @param programs which of its files can be called by their name
     * @param executable the files that its archive does not say it of
     * @param packages what it needs of Debian or Ubuntu, with a "|" between the names that one can have
     * @param browser the file that is one, which needs options in a container
     */
    private record Listed(String name, String title, String group, String description, String note, Boolean ai, List<String> hosts,
            List<Secret> secrets, Map<String, String> environment, List<String> programs, List<String> executable,
            List<String> packages, String browser, List<ListedVersion> versions) {

        Listed {
            ai = Boolean.TRUE.equals(ai);
            secrets = orEmpty(secrets);
            environment = environment == null ? Map.of() : environment;
            programs = orEmpty(programs);
            executable = orEmpty(executable);
            packages = orEmpty(packages);
            browser = browser == null ? "" : browser;
        }

        private static <T> List<T> orEmpty(List<T> list) {
            return list == null ? List.of() : list;
        }
    }

    /**
     * One that is installed in an image.
     *
     * @param environment what the image sets for it
     * @param files with the {@code install.sh} that is run
     */
    record Installed(String title, Map<String, String> environment, Map<String, byte[]> files) {}

    private record Choice(Listed tool, ListedVersion version) {

        String name() {
            return version.name().isEmpty() ? tool.name() : tool.name() + ":" + version.name();
        }
    }

    /** By name, in the order of the list. */
    private final Map<String, Listed> tools = new LinkedHashMap<>();
    private final byte[] script;

    Tools() throws IOException {
        this.script = read("install.sh");
        for (Listed tool : new JsonMapper().readValue(read("tools.json"), Listed[].class)) {
            tools.put(tool.name(), tool);
        }
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream content = Tools.class.getResourceAsStream(FOLDER + name)) {
            return content.readAllBytes();
        }
    }

    List<Tool> all() {
        return tools.values().stream().map(tool -> new Tool(tool.name(), tool.title(), tool.group(), tool.description(),
                tool.note(), tool.ai(), tool.hosts(), tool.secrets(),
                tool.versions().stream().map(version -> new Version(version.name(), version.exact())).toList())).toList();
    }

    /** @return the same in the order of the list, each with the version that it means */
    List<String> checked(Collection<String> ticks) {
        return choices(ticks).stream().map(Choice::name).toList();
    }

    private List<Choice> choices(Collection<String> ticks) {
        Map<String, Choice> chosen = new TreeMap<>();
        for (String tick : ticks == null ? List.<String>of() : ticks) {
            String[] parts = (tick == null ? "" : tick).split(":", 2);
            Listed tool = tools.get(parts[0]);
            if (tool == null) {
                throw new BadRequestException("There is no tool '" + parts[0] + "' in this version of Epi. The list is under"
                        + " Configurations, and in: epi tools");
            }
            ListedVersion version = parts.length == 1 ? tool.versions().getFirst()
                    : tool.versions().stream().filter(each -> !each.name().isEmpty() && each.name().equals(parts[1])).findFirst()
                            .orElseThrow(() -> new BadRequestException(versionsOf(tool)));
            Choice before = chosen.put(tool.name(), new Choice(tool, version));
            if (before != null && before.version() != version) {
                throw new BadRequestException("Only one version of " + tool.title() + " can be ticked");
            }
        }
        return tools.keySet().stream().filter(chosen::containsKey).map(chosen::get).toList();
    }

    private static String versionsOf(Listed tool) {
        List<String> names = tool.versions().stream().map(ListedVersion::name).filter(name -> !name.isEmpty()).toList();
        return names.isEmpty() ? "The version of " + tool.title() + " can't be chosen. Write only " + tool.name()
                : "The versions of " + tool.title() + " are " + String.join(", ", names) + ", such as " + tool.name() + ":"
                        + names.getFirst();
    }

    /** What a machine may reach with these tools. The person agreed to it with the tick, which names the hosts. */
    EpiConfig.Requests add(EpiConfig.Requests project, Collection<String> ticks) {
        boolean ai = project.ai();
        List<String> hosts = new ArrayList<>(project.network());
        List<EpiConfig.Secret> secrets = new ArrayList<>(project.secrets());
        for (Choice each : choices(ticks)) {
            ai |= each.tool().ai();
            hosts.addAll(each.tool().hosts());
            for (Secret secret : each.tool().secrets()) {
                secret.hosts().forEach(host -> secrets.add(new EpiConfig.Secret(secret.name(), host)));
            }
        }
        return new EpiConfig.Requests(ai, hosts.stream().distinct().toList(), secrets.stream().distinct().toList());
    }

    List<Installed> installed(Collection<String> ticks) {
        return choices(ticks).stream().map(this::installed).toList();
    }

    private Installed installed(Choice choice) {
        Listed tool = choice.tool();
        var lines = new StringBuilder();
        for (Part part : choice.version().files()) {
            String folder = part.folder().isEmpty() ? "." : part.folder();
            lines.append(String.join(" ", "amd64", part.amd64().sha256(), folder, part.amd64().url())).append('\n')
                    .append(String.join(" ", "arm64", part.arm64().sha256(), folder, part.arm64().url())).append('\n');
        }
        Map<String, byte[]> files = new TreeMap<>();
        files.put("install.sh", script);
        files.put("files", bytes(lines.toString()));
        files.put("programs", bytes(String.join("\n", tool.programs())));
        files.put("executable", bytes(String.join("\n", tool.executable())));
        files.put("packages", bytes(String.join("\n", tool.packages())));
        files.put("devcontainer-features.env", bytes("NAME='" + tool.name() + "'\nTITLE='" + tool.title() + "'\nBROWSER='"
                + tool.browser() + "'\n"));
        return new Installed(tool.title() + " " + choice.version().exact(),
                tool.environment(), files);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
