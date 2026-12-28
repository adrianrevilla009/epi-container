package dev.epi.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectFilesTest {

    @TempDir Path temp;

    @Test
    void packsEverythingExceptWhatGitIgnores() throws Exception {
        Path project = Files.createDirectory(temp.resolve("project"));
        new ProcessBuilder("git", "init", "-q").directory(project.toFile()).start().waitFor();
        Files.writeString(project.resolve(".gitignore"), ".env\n");
        Files.writeString(project.resolve(".env"), "SECRET=1");
        Files.createDirectory(project.resolve("src"));
        Files.writeString(project.resolve("src/näme.txt"), "content");

        Path archive = temp.resolve("a.tar.gz");
        ProjectFiles.pack(project, archive);
        Path unpacked = temp.resolve("unpacked");
        assertThat(ProjectFiles.unpack(Files.readAllBytes(archive), unpacked)).isEqualTo(2);
        assertThat(unpacked.resolve("src/näme.txt")).hasContent("content");
        assertThat(unpacked.resolve(".env")).doesNotExist();
    }

    @Test
    void refusesAFolderWithoutGit() {
        assertThatThrownBy(() -> ProjectFiles.pack(temp, temp.resolve("a"))).hasMessageContaining("not a git repository");
    }

    @Test
    void neverWritesOutsideTheTarget() throws Exception {
        assertThatThrownBy(() -> ProjectFiles.unpack(archiveWith("../evil"), temp.resolve("out")))
                .hasMessageContaining("outside");
        assertThat(temp.resolve("evil")).doesNotExist();
    }

    @Test
    void doesNotOverwriteOrFollowLinks() throws Exception {
        Path out = Files.createDirectory(temp.resolve("out"));
        Path elsewhere = Files.createDirectory(temp.resolve("elsewhere"));
        Files.createSymbolicLink(out.resolve("link"), elsewhere);
        Files.writeString(out.resolve("mine"), "mine");
        assertThatThrownBy(() -> ProjectFiles.unpack(archiveWith("link/evil"), out)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> ProjectFiles.unpack(archiveWith("mine"), out)).isInstanceOf(IOException.class);
        assertThat(elsewhere).isEmptyDirectory();
        assertThat(out.resolve("mine")).hasContent("mine");
    }

    @Test
    void removesTerminalControlCharacters() {
        byte[] clean = LogPrinter.withoutControlCharacters("a\u001b[1;31m\u001b]0;x\u0007\té\n".getBytes(StandardCharsets.UTF_8));
        assertThat(new String(clean, StandardCharsets.UTF_8)).isEqualTo("a]0;x\té\n");
    }

    private static byte[] archiveWith(String name) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(bytes))) {
            var entry = new TarArchiveEntry(name, true);
            entry.setSize(1);
            tar.putArchiveEntry(entry);
            tar.write(1);
            tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }
}
