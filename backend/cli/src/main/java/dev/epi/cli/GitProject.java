package dev.epi.cli;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The project's git repository. Nothing here touches the working folder, the index or the current branch. */
final class GitProject {

    private static final List<String> EPI = List.of("-c", "user.name=Epi", "-c", "user.email=epi@localhost");

    private final Path folder;
    private final Path root;
    /** The project's folder inside the repository, ending with a slash; empty if they are the same. */
    private final String prefix;

    GitProject(Path folder) throws IOException, InterruptedException {
        this.folder = folder;
        this.root = Path.of(git(folder, "rev-parse", "--show-toplevel")
                .orElseThrow(() -> new IOException(folder + " is not a git repository")).strip());
        this.prefix = git(folder, "rev-parse", "--show-prefix").orElse("").strip();
    }

    /** Names the project for approvals: its GitHub or other repository, or else its folder. */
    String source() throws IOException, InterruptedException {
        String remote = git(folder, "remote", "get-url", "origin").orElse("").strip();
        if (remote.isEmpty()) {
            return folder.toRealPath().toString();
        }
        String withoutPassword = remote.replaceFirst("^(\\w+://)[^/@]*@", "$1").replaceFirst("\\.git$", "");
        return prefix.isEmpty() ? withoutPassword : withoutPassword + "//" + prefix.replaceFirst("/$", "");
    }

    /** The files of the project, with uncommitted ones but without those that git ignores. */
    List<String> files() throws IOException, InterruptedException {
        String names = git(folder, "ls-files", "-z", "--cached", "--others", "--exclude-standard").orElse("");
        return names.isEmpty() ? List.of() : List.of(names.split("\0"));
    }

    /** Keeps the project's present state, uncommitted changes included, as the start of a run's branch. */
    void remember(UUID run) throws IOException, InterruptedException {
        withIndex(index -> {
            Optional<String> head = git(root, "rev-parse", "--verify", "--quiet", "HEAD^{commit}").map(String::strip);
            if (head.isPresent()) {
                must(index, null, "read-tree", "HEAD");
            }
            must(index, null, "add", "-A", "--", prefix.isEmpty() ? "." : prefix);
            String tree = must(index, null, "write-tree").strip();
            String start;
            if (head.isPresent() && git(root, "rev-parse", "HEAD^{tree}").orElse("").strip().equals(tree)) {
                start = head.get();
            } else {
                start = commit(tree, head.orElse(null), "Uncommitted changes when the run started");
            }
            must(Map.of(), null, "update-ref", reference(run), start);
            return null;
        });
    }

    /**
     * Makes a branch from what a run changed.
     *
     * @return false if this repository doesn't know the run
     */
    boolean createBranch(UUID run, String branch, String message, byte[] patch) throws IOException, InterruptedException {
        Optional<String> start = git(root, "rev-parse", "--verify", "--quiet", reference(run)).map(String::strip);
        if (start.isEmpty()) {
            return false;
        }
        withIndex(index -> {
            must(index, null, "read-tree", start.get());
            // Only the index: git refuses paths outside the repository and inside .git, and writes no files.
            List<String> apply = new ArrayList<>(List.of("apply", "--cached", "--binary", "--whitespace=nowarn"));
            if (!prefix.isEmpty()) {
                apply.add("--directory=" + prefix);
            }
            must(index, patch, apply.toArray(String[]::new));
            String result = commit(must(index, null, "write-tree").strip(), start.get(), message);
            must(Map.of(), null, "branch", "--no-track", branch, result); // refuses a name that exists
            must(Map.of(), null, "update-ref", "-d", reference(run));
            return null;
        });
        return true;
    }

    void forget(UUID run) throws IOException, InterruptedException {
        git(root, "update-ref", "-d", reference(run));
    }

    private static String reference(UUID run) {
        return "refs/epi/" + run;
    }

    private String commit(String tree, String parent, String message) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(EPI);
        command.addAll(List.of("commit-tree", tree, "-m", message));
        if (parent != null) {
            command.addAll(List.of("-p", parent));
        }
        return must(Map.of(), null, command.toArray(String[]::new)).strip();
    }

    private interface IndexWork {
        Void run(Map<String, String> environment) throws IOException, InterruptedException;
    }

    /** Works on an index of its own, so that what the person has staged stays as it is. */
    private void withIndex(IndexWork work) throws IOException, InterruptedException {
        Path directory = Files.createTempDirectory("epi-index-");
        Path index = directory.resolve("index");
        try {
            work.run(Map.of("GIT_INDEX_FILE", index.toString()));
        } finally {
            Files.deleteIfExists(index);
            Files.deleteIfExists(directory.resolve("index.lock"));
            Files.delete(directory);
        }
    }

    private String must(Map<String, String> environment, byte[] input, String... arguments)
            throws IOException, InterruptedException {
        var error = new StringBuilder();
        return run(root, environment, input, error, arguments)
                .orElseThrow(() -> new IOException("git could not do this: " + error.toString().strip()));
    }

    private static Optional<String> git(Path directory, String... arguments) throws IOException, InterruptedException {
        return run(directory, Map.of(), null, new StringBuilder(), arguments);
    }

    /** @return the output, or nothing if git reports an error */
    private static Optional<String> run(Path directory, Map<String, String> environment, byte[] input, StringBuilder error,
            String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Path errors = Files.createTempFile("epi-git-", ".txt");
        try {
            var builder = new ProcessBuilder(command).directory(directory.toFile()).redirectError(errors.toFile());
            builder.environment().putAll(environment);
            Process git = builder.start();
            Thread writer = Thread.startVirtualThread(() -> {
                try (var stdin = git.getOutputStream()) {
                    new ByteArrayInputStream(input == null ? new byte[0] : input).transferTo(stdin);
                } catch (IOException gitStoppedReading) {
                    // its exit code says why
                }
            });
            String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            writer.join();
            int code = git.waitFor();
            error.append(Files.readString(errors));
            return code == 0 ? Optional.of(output) : Optional.empty();
        } finally {
            Files.delete(errors);
        }
    }
}
