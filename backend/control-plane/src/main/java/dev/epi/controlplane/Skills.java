package dev.epi.controlplane;

import dev.epi.runner.ContainerSpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Public skills for the AI programs, which a person can tick for a machine. Epi has copies of them, each from one
 * commit, that {@code tools/skills.py} makes. They say only what an AI should do, never what it may do.
 */
@Component
class Skills {

    private static final String FOLDER = "skills/";
    /** At about this many characters, English text is one token. */
    private static final int CHARACTERS_OF_A_TOKEN = 4;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    /** Claude Code carries these out itself when it loads a skill, before the AI has seen anything. */
    private static final Pattern COMMAND_ON_LOADING = Pattern.compile("(?m)(^|\\s)!`|^\\s*```!");
    /** Characters that a person who reads the text can't see, or that show it in another order. */
    private static final Pattern HIDDEN = Pattern.compile(
            "[\\u00ad\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u206f\\ufeff\\x{e0000}-\\x{e007f}]");
    private static final Set<String> NOT_ALLOWED = Set.of("hooks", "allowed-tools");

    /** @param repository of GitHub, with its owner */
    record Source(String repository, String commit, String licence) {}

    private record Listed(String name, String group, String description, String note, String source, String path, String checksum) {}

    private record Catalogue(Map<String, Source> sources, List<Listed> skills) {}

    /**
     * @param note what a person should know before they tick it; or null
     * @param url where its files can be read
     * @param tokens about how much it adds to each conversation, and how much more when the AI uses it
     */
    record Skill(String name, String group, String description, String note, String source, String url, String licence,
            int tokens, int tokensInUse) {}

    /**
     * The skills of one machine.
     *
     * @param files by their name below {@link ContainerSpec#FILES}
     * @param plugins the folders, one for each source, that are plugins of Claude Code
     */
    record Ticked(Map<String, byte[]> files, List<String> plugins) {

        static final Ticked NONE = new Ticked(Map.of(), List.of());

        /** Where the skills themselves are. */
        List<String> folders() {
            return plugins.stream().map(plugin -> plugin + "/skills").toList();
        }
    }

    private final Map<String, Source> sources;
    /** By name, in the order of the list. */
    private final Map<String, Skill> skills = new LinkedHashMap<>();
    /** Everything in the folder, by its name there. */
    private final Map<String, byte[]> files;

    Skills() throws IOException {
        this.files = read();
        Catalogue catalogue = new JsonMapper().readValue(files.get("skills.json"), Catalogue.class);
        this.sources = catalogue.sources();
        for (Listed listed : catalogue.skills()) {
            Map<String, byte[]> own = below(listed.source() + "/" + listed.name() + "/");
            check(listed.name(), listed.checksum(), own);
            Source source = sources.get(listed.source());
            String text = new String(own.get("SKILL.md"), StandardCharsets.UTF_8);
            String always = listed.name() + settings(listed.name(), text).get("description");
            Skill before = skills.put(listed.name(), new Skill(listed.name(), listed.group(), listed.description(), listed.note(),
                    listed.source(), "https://github.com/" + source.repository() + "/tree/" + source.commit() + "/" + listed.path(),
                    source.licence(), always.length() / CHARACTERS_OF_A_TOKEN, text.length() / CHARACTERS_OF_A_TOKEN));
            if (before != null) {
                throw new IllegalStateException("There are two skills '" + listed.name() + "'");
            }
        }
    }

    List<Skill> all() {
        return List.copyOf(skills.values());
    }

    /** @return the same without repetitions, in the order of the list */
    List<String> checked(Collection<String> names) {
        if (names == null) {
            return List.of();
        }
        for (String name : names) {
            if (name == null || !skills.containsKey(name)) {
                throw new BadRequestException("There is no skill '" + name + "' in this version of Epi. The list is under"
                        + " Configurations, and in: epi skills");
            }
        }
        return skills.keySet().stream().filter(names::contains).toList();
    }

    Ticked ticked(Collection<String> names) {
        Map<String, byte[]> placed = new TreeMap<>();
        Set<String> plugins = new TreeSet<>();
        for (String name : checked(names)) {
            String source = skills.get(name).source();
            String plugin = FOLDER + source;
            if (plugins.add(ContainerSpec.FILES + plugin)) {
                String description = "Skills from github.com/" + sources.get(source).repository();
                placed.put(plugin + "/.claude-plugin/plugin.json", new JsonMapper().writeValueAsBytes(Map.of(
                        "name", source, "version", sources.get(source).commit(), "description", description)));
                for (String text : List.of("LICENSE", "NOTICE")) {
                    if (files.containsKey(source + "/" + text)) {
                        placed.put(plugin + "/" + text, files.get(source + "/" + text));
                    }
                }
            }
            below(source + "/" + name + "/").forEach((file, content) ->
                    placed.put(plugin + "/skills/" + name + "/" + file, content));
        }
        return new Ticked(placed, List.copyOf(plugins));
    }

    private Map<String, byte[]> below(String folder) {
        Map<String, byte[]> found = new TreeMap<>();
        files.forEach((name, content) -> {
            if (name.startsWith(folder)) {
                found.put(name.substring(folder.length()), content);
            }
        });
        return found;
    }

    private static Map<String, byte[]> read() throws IOException {
        var resolver = new PathMatchingResourcePatternResolver();
        String list = resolver.getResource("classpath:" + FOLDER + "skills.json").getURL().toString();
        String folder = list.substring(0, list.length() - "skills.json".length());
        Map<String, byte[]> files = new TreeMap<>();
        for (Resource resource : resolver.getResources("classpath:" + FOLDER + "**")) {
            String address = resource.getURL().toString();
            if (address.endsWith("/") || !resource.isReadable()) {
                continue;
            }
            try (InputStream content = resource.getInputStream()) {
                files.put(UriUtils.decode(address.substring(folder.length()), StandardCharsets.UTF_8), content.readAllBytes());
            }
        }
        return files;
    }

    /** Refuses a skill that does more than give the AI something to read, or that is not the one that was reviewed. */
    static void check(String name, String checksum, Map<String, byte[]> files) {
        if (!NAME.matcher(name).matches() || !files.containsKey("SKILL.md")) {
            throw refused(name, "it has no SKILL.md, or its name can't be used");
        }
        List<String> texts = new ArrayList<>();
        files.forEach((file, content) -> {
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
            } catch (CharacterCodingException e) {
                throw refused(name, file + " is not text");
            }
            if (HIDDEN.matcher(text).find()) {
                throw refused(name, file + " has characters that can't be seen");
            }
            if (file.endsWith(".md") && COMMAND_ON_LOADING.matcher(text).find()) {
                throw refused(name, file + " has a command that is carried out on loading");
            }
            texts.add(file + "\n" + sha256(content) + "\n");
        });
        Map<?, ?> settings = settings(name, new String(files.get("SKILL.md"), StandardCharsets.UTF_8));
        if (!name.equals(settings.get("name")) || !(settings.get("description") instanceof String)) {
            throw refused(name, "SKILL.md has another name, or no description");
        }
        for (Object key : settings.keySet()) {
            if (NOT_ALLOWED.contains(String.valueOf(key))) {
                throw refused(name, "SKILL.md has '" + key + "'");
            }
        }
        if (!sha256(String.join("", texts).getBytes(StandardCharsets.UTF_8)).equals(checksum)) {
            throw refused(name, "its files are not those of its checksum. See tools/skills.py");
        }
    }

    /** What is between the first two lines of dashes. */
    private static Map<?, ?> settings(String name, String text) {
        String[] parts = text.split("(?m)^---\\R", 3);
        try {
            if (parts.length == 3 && parts[0].isEmpty()
                    && new Yaml(new SafeConstructor(new LoaderOptions())).load(parts[1]) instanceof Map<?, ?> settings) {
                return settings;
            }
        } catch (YAMLException e) {
            throw refused(name, "the settings in SKILL.md can't be read: " + e.getMessage());
        }
        throw refused(name, "SKILL.md does not begin with settings");
    }

    private static IllegalStateException refused(String name, String reason) {
        return new IllegalStateException("The skill '" + name + "' can't be offered: " + reason);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
