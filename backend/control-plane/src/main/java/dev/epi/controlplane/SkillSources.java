package dev.epi.controlplane;

import dev.epi.controlplane.SkillSourceStore.Copy;
import dev.epi.controlplane.SkillSourceStore.LeftOut;
import dev.epi.controlplane.SkillSourceStore.Source;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

/**
 * A person's own git repositories with skills. Epi copies the skills of the newest commit when a person adds or updates
 * a source, and never by itself, so that a push to the repository alone doesn't change what an AI does.
 */
@Service
class SkillSources {

    private static final String FILE = "SKILL.md";
    private static final int MAX_SKILLS = 500;
    private static final int LONGEST_DESCRIPTION = 200;

    private final SkillSourceStore store;
    private final Skills skills;
    private final Projects projects;

    SkillSources(SkillSourceStore store, Skills skills, Projects projects) {
        this.store = store;
        this.skills = skills;
        this.projects = projects;
    }

    /**
     * @param skills the names under which they can be ticked
     * @param gone what is ticked somewhere, but no longer in the source, with the place
     */
    record View(String name, String url, String branch, String gitCommit, Instant updatedAt, List<String> skills,
            List<LeftOut> leftOut, List<String> gone) {}

    List<View> all() {
        List<Skills.Skill> offered = store.skills();
        return store.all().stream().map(source -> view(source, offered)).toList();
    }

    private View view(Source source, List<Skills.Skill> offered) {
        List<String> names = offered.stream().filter(skill -> skill.source().equals(source.name())).map(Skills.Skill::name).toList();
        return new View(source.name(), source.url(), source.branch(), source.gitCommit(), source.updatedAt(), names, source.leftOut(),
                store.ticks(source.name()).stream().filter(tick -> !names.contains(tick.skill()))
                        .map(tick -> tick.skill() + " in " + tick.where()).toList());
    }

    /** Adds it, or replaces the one of this name. */
    View put(String name, String url, String branch) throws IOException {
        MachineSettings.checkedName(name);
        if (skills.isPublicSource(name)) {
            throw new BadRequestException("The name '" + name + "' is taken by a source of public skills. Choose another one");
        }
        if (url == null || url.isBlank()) {
            throw new BadRequestException("url is required");
        }
        return copy(name, GitServer.checked(url), branch == null ? "" : branch.strip());
    }

    /** Takes over the newest commit. */
    View update(String name) throws IOException {
        Source source = required(name);
        return copy(name, source.url(), source.branch());
    }

    void delete(String name) {
        required(name);
        Set<String> places = store.ticks(name).stream().map(SkillSourceStore.Tick::where)
                .collect(Collectors.toCollection(TreeSet::new));
        if (!places.isEmpty()) {
            throw new BadRequestException("Its skills are ticked in " + String.join(", ", places) + ". Remove them there first");
        }
        store.delete(name);
    }

    private Source required(String name) {
        return store.find(name).orElseThrow(() -> new BadRequestException("There is no skill source '" + name + "'"));
    }

    private View copy(String name, String url, String branch) throws IOException {
        String commit = projects.newestCommit(url, branch);
        Path archive = projects.download(url, commit);
        Found found;
        try {
            found = find(archive, url, commit);
        } finally {
            RunService.delete(archive);
        }
        if (found.skills().isEmpty()) {
            throw new BadRequestException(found.leftOut().isEmpty()
                    ? "There are no skills in this repository. A skill is a folder with a " + FILE
                    : "None of the skills in this repository can be offered. " + found.leftOut().stream().limit(5)
                            .map(each -> each.path() + ": " + each.reason()).collect(Collectors.joining(". ")));
        }
        store.save(name, url, branch, commit, found.leftOut(), found.skills());
        return view(required(name), store.skills());
    }

    record Found(List<Copy> skills, List<LeftOut> leftOut) {}

    /** Every folder with a SKILL.md is a skill, wherever it is. What is below such a folder belongs to it. */
    static Found find(Path archive, String url, String commit) {
        Set<String> folders = ProjectArchive.foldersWith(archive, FILE);
        if (folders.size() > 1) {
            folders.remove(""); // it is about the repository, whose skills are in folders
        }
        if (folders.size() > MAX_SKILLS) {
            throw new BadRequestException("A source can have up to " + MAX_SKILLS + " skills, and this one has " + folders.size());
        }
        Map<String, Copy> copies = new LinkedHashMap<>();
        List<LeftOut> leftOut = new ArrayList<>();
        ProjectArchive.readFolders(archive, folders).forEach((path, content) -> {
            try {
                Copy copy = copy(path, content, url, commit);
                Copy before = copies.putIfAbsent(copy.name(), copy);
                // Some repositories have the same skill once for each AI program.
                if (before != null && !before.files().equals(copy.files())) {
                    throw new Skills.RefusedException(copy.name(), "another folder has a skill of this name");
                }
            } catch (Skills.RefusedException e) {
                leftOut.add(new LeftOut(path.isEmpty() ? FILE : path, e.reason()));
            }
        });
        return new Found(List.copyOf(copies.values()), leftOut);
    }

    private static Copy copy(String path, ProjectArchive.Folder folder, String url, String commit) {
        String name = path.isEmpty() ? repositoryName(url) : path.substring(path.lastIndexOf('/') + 1);
        if (folder.problem() != null) {
            throw new Skills.RefusedException(name, folder.problem());
        }
        Map<String, byte[]> files = new TreeMap<>(folder.files());
        files.computeIfPresent(FILE, (file, content) -> Skills.adapted(name, content));
        Skills.check(name, files);
        String text = new String(files.get(FILE), StandardCharsets.UTF_8);
        String description = Skills.description(name, text);
        Map<String, String> texts = new TreeMap<>();
        files.forEach((file, content) -> texts.put(file, new String(content, StandardCharsets.UTF_8)));
        return new Copy(name, shortened(description), address(url, commit, path), Skills.tokens(name + description),
                Skills.tokens(text), texts);
    }

    private static String shortened(String description) {
        String line = description.replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        if (line.length() <= LONGEST_DESCRIPTION) {
            return line;
        }
        int end = line.lastIndexOf(' ', LONGEST_DESCRIPTION);
        return line.substring(0, end > 0 ? end : LONGEST_DESCRIPTION) + "…";
    }

    /** Where a person can read it. Only GitHub's addresses are known; for others it is the repository. */
    private static String address(String url, String commit, String path) {
        String repository = url.replaceFirst("\\.git$", "");
        return "github.com".equals(URI.create(url).getHost())
                ? repository + "/tree/" + commit + (path.isEmpty() ? "" : "/" + UriUtils.encodePath(path, StandardCharsets.UTF_8))
                : repository;
    }

    private static String repositoryName(String url) {
        String repository = url.replaceFirst("\\.git$", "");
        return repository.substring(repository.lastIndexOf('/') + 1);
    }
}
