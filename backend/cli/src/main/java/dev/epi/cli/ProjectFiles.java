package dev.epi.cli;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;

/** Packs a project for a container, and unpacks what comes back. */
final class ProjectFiles {

    private ProjectFiles() {}

    /**
     * Packs the project as it is now, with uncommitted changes. Files that git ignores
     * stay out, because that is where secrets and build output usually are.
     */
    static void pack(Path project, Path archive) throws IOException, InterruptedException {
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(
                new BufferedOutputStream(Files.newOutputStream(archive))), "UTF-8")) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            for (String name : gitFiles(project)) {
                Path file = project.resolve(name);
                if (Files.isSymbolicLink(file)) {
                    var entry = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
                    entry.setLinkName(Files.readSymbolicLink(file).toString());
                    tar.putArchiveEntry(entry);
                    tar.closeArchiveEntry();
                } else if (Files.isRegularFile(file)) { // not so for deleted files and submodules
                    var entry = new TarArchiveEntry(name);
                    entry.setSize(Files.size(file));
                    entry.setMode(Files.isExecutable(file) ? 0755 : 0644);
                    tar.putArchiveEntry(entry);
                    Files.copy(file, tar);
                    tar.closeArchiveEntry();
                }
            }
        }
    }

    /** Names the project for approvals: its GitHub or other repository, or else its folder. */
    static String source(Path project) throws IOException, InterruptedException {
        // The folder inside the repository, because a repository can hold several projects.
        String inside = git(project, "rev-parse", "--show-prefix").orElse("").strip();
        String remote = git(project, "remote", "get-url", "origin").orElse("").strip();
        if (remote.isEmpty()) {
            return project.toRealPath().toString();
        }
        String withoutPassword = remote.replaceFirst("^(\\w+://)[^/@]*@", "$1").replaceFirst("\\.git$", "");
        return inside.isEmpty() ? withoutPassword : withoutPassword + "//" + inside.replaceFirst("/$", "");
    }

    private static String[] gitFiles(Path project) throws IOException, InterruptedException {
        String names = git(project, "ls-files", "-z", "--cached", "--others", "--exclude-standard")
                .orElseThrow(() -> new IOException(project + " is not a git repository"));
        return names.isEmpty() ? new String[0] : names.split("\0");
    }

    /** @return the output, or nothing if git reports an error */
    private static Optional<String> git(Path project, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process git = new ProcessBuilder(command)
                .directory(project.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return git.waitFor() == 0 ? Optional.of(output) : Optional.empty();
    }

    /** Only regular files are written, and only inside {@code target}: the archive comes from a container. */
    static int unpack(byte[] archive, Path target) throws IOException {
        Path root = Files.createDirectories(target).toRealPath();
        int count = 0;
        try (var tar = new TarArchiveInputStream(new GzipCompressorInputStream(new ByteArrayInputStream(archive)))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                if (!entry.isFile()) {
                    continue;
                }
                Path file = root.resolve(entry.getName()).normalize();
                if (!file.startsWith(root) || file.equals(root)) {
                    throw new IOException("The results contain a path outside the target folder: " + entry.getName());
                }
                Path parent = Files.createDirectories(file.getParent());
                if (!parent.toRealPath().startsWith(root) || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException(file + " already exists");
                }
                Files.copy(tar, file);
                count++;
            }
        }
        return count;
    }
}
