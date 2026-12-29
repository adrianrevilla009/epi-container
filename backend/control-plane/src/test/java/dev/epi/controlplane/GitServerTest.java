package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uses a repository on disk. tests/end-to-end.sh does the same over HTTPS, with a token. */
class GitServerTest {

    @TempDir Path temp;
    private Path work;
    private String url;
    private final GitServer git = new GitServer(new Secrets(new EpiProperties(null, Path.of("/none"), null, null, null, null, null, null), null));

    @BeforeEach
    void createRepository() throws Exception {
        work = Files.createDirectory(temp.resolve("work"));
        git("init", "-q", "-b", "main");
        Files.createDirectory(work.resolve("src"));
        Files.writeString(work.resolve("src/old name.txt"), "one\ntwo\n");
        Files.write(work.resolve("picture"), new byte[] {0, 1, 2, 3});
        Files.createSymbolicLink(work.resolve("link"), Path.of("src"));
        commit("first");
        git("tag", "-a", "v1", "-m", "a tag");
        Files.writeString(work.resolve("src/run.sh"), "#!/bin/sh\n");
        work.resolve("src/run.sh").toFile().setExecutable(true);
        commit("second");
        git("clone", "-q", "--bare", ".", temp.resolve("server").toString());
        url = temp.resolve("server").toUri().toString();
    }

    @Test
    void findsTheNewestCommitOfABranchOrTag() throws Exception {
        String second = git("rev-parse", "HEAD");
        assertThat(git.newestCommit(url, "")).isEqualTo(second);
        assertThat(git.newestCommit(url, "main")).isEqualTo(second);
        assertThat(git.newestCommit(url, "v1")).isEqualTo(git("rev-parse", "HEAD~1"));
        assertThatThrownBy(() -> git.newestCommit(url, "other")).hasMessageContaining("no branch or tag other");
    }

    @Test
    void downloadsTheFilesOfOneCommit() throws Exception {
        Path archive = temp.resolve("project.tar.gz");
        git.download(url, git("rev-parse", "HEAD"), archive);
        assertThat(ProjectArchive.read(archive, Set.of("src/old name.txt"))).containsValue("one\ntwo\n");
        String list = output(temp, "tar", "-tvzf", archive.toString());
        assertThat(list).contains("-rwxr-xr-x", "src/run.sh", "link -> src", "picture");
        assertThatThrownBy(() -> git.download(url, "main", archive)).hasMessageContaining("not a commit");
    }

    @Test
    void pushesChangesAsANewBranchOnly() throws Exception {
        String base = git("rev-parse", "HEAD");
        git("mv", "src/old name.txt", "new.txt");
        Files.writeString(work.resolve("src/run.sh"), "#!/bin/sh\necho hello\n");
        Files.write(work.resolve("picture"), new byte[] {0, 9, 8, 7, 6});
        git("add", "-A");
        // What Changes gets from a container.
        byte[] patch = output(work, "git", "diff", "--binary", "--cached", "HEAD").getBytes(StandardCharsets.ISO_8859_1);

        git.push(url, base, patch, "epi/fix-1", "A change\n");

        git("fetch", "-q", url, "epi/fix-1");
        assertThat(git("rev-parse", "FETCH_HEAD^")).isEqualTo(base);
        assertThat(git("rev-parse", "FETCH_HEAD^{tree}")).isEqualTo(git("write-tree"));
        assertThat(git("log", "-1", "--format=%an: %s", "FETCH_HEAD")).isEqualTo("Epi: A change");

        String first = git("rev-parse", "FETCH_HEAD");
        assertThatThrownBy(() -> git.push(url, base, patch, "epi/fix-1", "Again")).hasMessageContaining("exists already");
        git("fetch", "-q", url, "epi/fix-1");
        assertThat(git("rev-parse", "FETCH_HEAD")).isEqualTo(first);
    }

    @Test
    void acceptsOnlyPlainHttpsAddresses() {
        assertThat(GitServer.checked(" https://GitHub.com/you/Project/ ")).isEqualTo("https://github.com/you/Project");
        for (String bad : List.of("http://github.com/a/b", "file:///etc", "git@github.com:a/b", "ssh://github.com/a/b",
                "https://token@github.com/a/b", "https://github.com", "https://github.com/a?b", "/etc", "https:// x/y")) {
            assertThatThrownBy(() -> GitServer.checked(bad)).as(bad).isInstanceOf(BadRequestException.class);
        }
        assertThat(GitServer.tokenName("git.my-company.com")).isEqualTo("GIT_TOKEN_GIT_MY_COMPANY_COM");
    }

    private void commit(String message) throws Exception {
        git("add", "-A");
        git("-c", "user.name=Test", "-c", "user.email=test@localhost", "commit", "-qm", message);
    }

    private String git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@localhost"));
        command.addAll(List.of(arguments));
        return output(work, command.toArray(String[]::new)).strip();
    }

    private static String output(Path directory, String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        assertThat(process.waitFor()).as(output).isZero();
        return output;
    }
}
