package dev.epi.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitProjectTest {

    private static final String PATCH = """
            diff --git a/file b/file
            --- a/file
            +++ b/file
            @@ -1 +1 @@
            -uncommitted
            +changed by the run
            diff --git a/new b/new
            new file mode 100644
            --- /dev/null
            +++ b/new
            @@ -0,0 +1 @@
            +added
            """;

    @TempDir Path repository;

    private final UUID run = UUID.randomUUID();

    @BeforeEach
    void createRepository() throws Exception {
        git("init", "-q", "-b", "main");
        Files.createDirectory(repository.resolve("app"));
        Files.writeString(repository.resolve("app/file"), "committed\n");
        git("add", "-A");
        git("-c", "user.name=a", "-c", "user.email=a@b", "commit", "-q", "-m", "first");
        git("remote", "add", "origin", "https://me:password@example.com/me/repo.git");
        Files.writeString(repository.resolve("app/file"), "uncommitted\n");
    }

    @Test
    void namesTheProjectWithoutAPassword() throws Exception {
        assertThat(new GitProject(repository).source()).isEqualTo("https://example.com/me/repo");
        assertThat(new GitProject(repository.resolve("app")).source()).isEqualTo("https://example.com/me/repo//app");
    }

    @Test
    void makesABranchAndLeavesEverythingElseAlone() throws Exception {
        String before = git("status", "--porcelain") + git("rev-parse", "HEAD");
        var project = new GitProject(repository.resolve("app"));
        project.remember(run);
        Files.writeString(repository.resolve("app/file"), "changed while the run was busy\n");
        assertThat(project.createBranch(run, "epi/test", "message", PATCH.getBytes(StandardCharsets.UTF_8))).isTrue();

        assertThat(git("show", "epi/test:app/file")).isEqualTo("changed by the run\n");
        assertThat(git("show", "epi/test:app/new")).isEqualTo("added\n");
        assertThat(git("log", "--format=%s", "epi/test"))
                .isEqualTo("message\nUncommitted changes when the run started\nfirst\n");
        assertThat(git("status", "--porcelain") + git("rev-parse", "HEAD")).isEqualTo(before);
        assertThat(repository.resolve("app/file")).hasContent("changed while the run was busy");
        assertThat(git("for-each-ref", "refs/epi")).isEmpty();
    }

    @Test
    void neverReplacesABranch() throws Exception {
        var project = new GitProject(repository.resolve("app"));
        project.remember(run);
        assertThatThrownBy(() -> project.createBranch(run, "main", "m", PATCH.getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("already exists");
    }

    @Test
    void refusesAPatchThatLeavesTheRepository() throws Exception {
        var project = new GitProject(repository.resolve("app"));
        project.remember(run);
        for (String path : new String[] {"../../evil", ".git/hooks/evil"}) {
            String patch = PATCH.replace("a/new b/new", "a/" + path + " b/" + path).replace("+++ b/new", "+++ b/" + path);
            assertThatThrownBy(() -> project.createBranch(run, "epi/x", "m", patch.getBytes(StandardCharsets.UTF_8)))
                    .hasMessageContaining("evil");
        }
        assertThat(git("branch", "--list", "epi/x")).isEmpty();
    }

    private String git(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process git = new ProcessBuilder(command).directory(repository.toFile()).redirectErrorStream(true).start();
        String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(git.waitFor()).as(output).isZero();
        return output;
    }
}
