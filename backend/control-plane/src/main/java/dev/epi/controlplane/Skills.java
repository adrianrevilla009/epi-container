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
import java.util.regex.Matcher;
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
 * Skills for the AI programs, which a person can tick for a machine. Epi has copies of public ones, each from one
 * commit, that {@code tools/skills.py} makes. Those of the person's own {@link SkillSources} come from the database.
 * They say only what an AI should do, never what it may do.
 */
@Component
class Skills {

    /** Between the source and the name of a skill of the person's own, so that it can have the name of a public one. */
    static final String OF_SOURCE = ":";
    private static final String FOLDER = "skills/";
    /** At about this many characters, English text is one token. */
    private static final int CHARACTERS_OF_A_TOKEN = 4;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    /** Claude Code carries these out itself when it loads a skill, before the AI has seen anything. */
    private static final Pattern COMMAND_ON_LOADING = Pattern.compile("(?m)(^|\\s)!`|^\\s*```!");
    /** Characters that a person who reads the text can't see, or that show it in another order. */
    private static final Pattern HIDDEN = Pattern.compile(
            "[\\u00ad\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u206f\\ufeff\\x{e0000}-\\x{e007f}]");
    /** A setting on one line whose value has a colon in it, or a comment, and no quotes around it. */
    private static final Pattern UNQUOTED = Pattern.compile("(?m)^([\\w-]+: +)([^\\s'\"\\[{|>&*!].*(?:: | #).*?)[ \\r]*$");
    private static final Set<String> NOT_ALLOWED = Set.of("hooks", "allowed-tools");

    /** @param repository of GitHub, with its owner */
    record Source(String repository, String commit, String licence) {}

    private record Listed(String name, String group, String description, String note, String source, String path, String checksum) {}

    private record Catalogue(Map<String, Source> sources, List<Listed> skills) {}

    /** The skills of the person's own sources. Their names begin with the source. */
    interface Own {

        List<Skill> skills();

        /** @param name without the source */
        Map<String, byte[]> files(String source, String name);

        Origin origin(String source);
    }

    record Origin(String url, String commit) {}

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
    private final Own own;
    /** The public ones by name, in the order of the list. */
    private final Map<String, Skill> skills = new LinkedHashMap<>();
    /** Everything in the folder, by its name there. */
    private final Map<String, byte[]> files;

    Skills(Own own) throws IOException {
        this.own = own;
        this.files = read();
        Catalogue catalogue = new JsonMapper().readValue(files.get("skills.json"), Catalogue.class);
        this.sources = catalogue.sources();
        for (Listed listed : catalogue.skills()) {
            Map<String, byte[]> its = below(listed.source() + "/" + listed.name() + "/");
            check(listed.name(), listed.checksum(), its);
            Source source = sources.get(listed.source());
            String text = new String(its.get("SKILL.md"), StandardCharsets.UTF_8);
            String always = listed.name() + description(listed.name(), text);
            Skill before = skills.put(listed.name(), new Skill(listed.name(), listed.group(), listed.description(), listed.note(),
                    listed.source(), "https://github.com/" + source.repository() + "/tree/" + source.commit() + "/" + listed.path(),
                    source.licence(), tokens(always), tokens(text)));
            if (before != null) {
                throw new IllegalStateException("There are two skills '" + listed.name() + "'");
            }
        }
    }

    /** The person's own come first. */
    List<Skill> all() {
        List<Skill> all = new ArrayList<>(own.skills());
        all.addAll(skills.values());
        return all;
    }

    boolean isPublicSource(String name) {
        return sources.containsKey(name);
    }

    /** @return the same without repetitions, in the order of the list */
    List<String> checked(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        List<String> offered = all().stream().map(Skill::name).toList();
        for (String name : names) {
            if (name == null || !offered.contains(name)) {
                throw unknown(name);
            }
        }
        return offered.stream().filter(names::contains).toList();
    }

    static BadRequestException unknown(String name) {
        return new BadRequestException(name != null && name.contains(OF_SOURCE)
                ? "There is no skill '" + name + "' in your skill sources. The list is in the app under Skills, and in: epi skill-source list"
                : "There is no skill '" + name + "' in this version of Epi. The list is under Configurations, and in: epi skills");
    }

    /** @return the name that a skill has in its source */
    static String withoutSource(String name) {
        return name.substring(name.indexOf(OF_SOURCE) + 1);
    }

    Ticked ticked(Collection<String> names) {
        Map<String, byte[]> placed = new TreeMap<>();
        Set<String> plugins = new TreeSet<>();
        for (String each : checked(names)) {
            boolean isOwn = !skills.containsKey(each);
            String name = withoutSource(each);
            String source = isOwn ? each.substring(0, each.indexOf(OF_SOURCE)) : skills.get(each).source();
            String plugin = FOLDER + source;
            if (plugins.add(ContainerSpec.FILES + plugin)) {
                Origin origin = isOwn ? own.origin(source)
                        : new Origin("github.com/" + sources.get(source).repository(), sources.get(source).commit());
                placed.put(plugin + "/.claude-plugin/plugin.json", new JsonMapper().writeValueAsBytes(Map.of(
                        "name", source, "version", origin.commit(), "description", "Skills from " + origin.url())));
                for (String text : List.of("LICENSE", "NOTICE")) {
                    if (!isOwn && files.containsKey(source + "/" + text)) {
                        placed.put(plugin + "/" + text, files.get(source + "/" + text));
                    }
                }
            }
            (isOwn ? own.files(source, name) : below(source + "/" + name + "/")).forEach((file, content) ->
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

    /** Refuses a skill that {@link #check(String, Map)} does, or that is not the one that was reviewed. */
    static void check(String name, String checksum, Map<String, byte[]> files) {
        check(name, files);
        var texts = new StringBuilder();
        files.forEach((file, content) -> texts.append(file).append('\n').append(sha256(content)).append('\n'));
        if (!sha256(texts.toString().getBytes(StandardCharsets.UTF_8)).equals(checksum)) {
            throw refused(name, "its files are not those of its checksum. See tools/skills.py");
        }
    }

    /** Refuses a skill that does more than give the AI something to read. */
    static void check(String name, Map<String, byte[]> files) {
        if (!NAME.matcher(name).matches() || !files.containsKey("SKILL.md")) {
            throw refused(name, "it has no SKILL.md, or its name can't be used");
        }
        files.forEach((file, content) -> {
            if (List.of(file.split("/")).contains("..")) {
                throw refused(name, "a file is not in its folder");
            }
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
    }

    /** Does what {@code adapt} in {@code tools/skills.py} does. A skill without a name gets one. */
    static byte[] adapted(String name, byte[] content) {
        String text = new String(content, StandardCharsets.UTF_8);
        Map<?, ?> before;
        boolean valid = true;
        try {
            before = settings(name, text);
        } catch (RefusedException e) {
            before = settings(name, quoted(text));
            valid = false;
        }
        Map<Object, Object> settings = new LinkedHashMap<>(before);
        settings.put("name", name);
        settings.remove("allowed-tools");
        if (valid && settings.equals(before)) {
            return content;
        }
        return ("---\n" + new Yaml(new SafeConstructor(new LoaderOptions())).dumpAsMap(settings) + "---\n" + parts(text)[2])
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Many people write "description: Fix a bug: find it", which Claude Code reads, although it is not valid YAML. */
    private static String quoted(String text) {
        String[] parts = parts(text);
        if (parts.length < 3) {
            return text;
        }
        parts[1] = UNQUOTED.matcher(parts[1]).replaceAll(line ->
                Matcher.quoteReplacement(line.group(1) + "'" + line.group(2).replace("'", "''") + "'"));
        return String.join("---\n", parts);
    }

    /** Of a SKILL.md that was checked. */
    static String description(String name, String text) {
        return (String) settings(name, text).get("description");
    }

    static int tokens(String text) {
        return text.length() / CHARACTERS_OF_A_TOKEN;
    }

    private static String[] parts(String text) {
        return text.split("(?m)^---\\R", 3);
    }

    /** What is between the first two lines of dashes. */
    private static Map<?, ?> settings(String name, String text) {
        String[] parts = parts(text);
        try {
            if (parts.length == 3 && parts[0].isEmpty()
                    && new Yaml(new SafeConstructor(new LoaderOptions())).load(parts[1]) instanceof Map<?, ?> settings) {
                return settings;
            }
        } catch (YAMLException e) {
            throw refused(name, "the settings in SKILL.md can't be read: " + String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
        }
        throw refused(name, "SKILL.md does not begin with settings");
    }

    static final class RefusedException extends IllegalStateException {

        private final String reason;

        RefusedException(String name, String reason) {
            super("The skill '" + name + "' can't be offered: " + reason);
            this.reason = reason;
        }

        String reason() {
            return reason;
        }
    }

    private static RefusedException refused(String name, String reason) {
        return new RefusedException(name, reason);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
