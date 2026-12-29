package dev.epi.controlplane;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.UnsupportedCredentialItem;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.patch.Patch;
import org.eclipse.jgit.patch.PatchApplier;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

/**
 * Fetches projects from GitHub or any other git server, and pushes branches there. Nothing is checked
 * out, so no file or hook of a project does anything here.
 */
@Component
class GitServer {

    private static final int TIMEOUT_SECONDS = 60;
    private static final int MAX_FILE = 200 << 20;
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

    private final Secrets secrets;

    GitServer(Secrets secrets) {
        this.secrets = secrets;
    }

    /** Checks an address that a person typed, and gives it one spelling. */
    static String checked(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("This is not a web address: " + url.strip());
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getPath().length() < 2) {
            throw new BadRequestException("The address must look like https://github.com/you/project");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new BadRequestException("The address must not have a password, '?' or '#'. Tokens go in ~/.epi/secrets");
        }
        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT) + port + uri.getRawPath().replaceFirst("/+$", "");
    }

    /** The name of the secret that holds the token for a git server, such as GIT_TOKEN_GITHUB_COM. */
    static String tokenName(String host) {
        return Secrets.GIT_TOKEN + host.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
    }

    /**
     * @param branch or tag; empty for the default branch
     * @return the newest commit
     */
    String newestCommit(String url, String branch) {
        return newestCommit(url, branch, null);
    }

    /** @param workspace whose own token counts first; null for none */
    String newestCommit(String url, String branch, UUID workspace) {
        try {
            LsRemoteCommand command = with(Git.lsRemoteRepository().setRemote(url), url, workspace);
            var refs = command.callAsMap();
            Ref found = branch.isEmpty() ? refs.get(Constants.HEAD) : null;
            for (String prefix : new String[] {Constants.R_HEADS, Constants.R_TAGS}) {
                found = found == null && !branch.isEmpty() ? refs.get(prefix + branch) : found;
            }
            if (found == null) {
                throw new BadRequestException(branch.isEmpty() ? "This repository is empty" : "There is no branch or tag " + branch);
            }
            // An annotated tag points to its commit.
            return (found.getPeeledObjectId() == null ? found.getObjectId() : found.getPeeledObjectId()).name();
        } catch (GitAPIException e) {
            throw refused(url, e);
        }
    }

    /** Writes the files of a commit to {@code target}, in the form that {@link ProjectArchive} reads. */
    void download(String url, String commit, Path target) {
        download(url, commit, target, null);
    }

    void download(String url, String commit, Path target, UUID workspace) {
        withCommit(url, commit, workspace, (git, id) -> {
            Repository repository = git.getRepository();
            try (OutputStream file = Files.newOutputStream(target);
                    var tar = new TarArchiveOutputStream(new GZIPOutputStream(file), "UTF-8");
                    var commits = new RevWalk(repository);
                    var files = new TreeWalk(repository)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                files.addTree(commits.parseCommit(id).getTree());
                files.setRecursive(true);
                while (files.next()) {
                    add(tar, files);
                }
            }
            return null;
        });
    }

    private static void add(TarArchiveOutputStream tar, TreeWalk files) throws IOException {
        FileMode mode = files.getFileMode();
        if (mode == FileMode.GITLINK) {
            return; // a submodule, which is another repository
        }
        ObjectLoader content = files.getObjectReader().open(files.getObjectId(0));
        TarArchiveEntry entry;
        if (mode == FileMode.SYMLINK) {
            entry = new TarArchiveEntry(files.getPathString(), TarConstants.LF_SYMLINK);
            entry.setLinkName(new String(content.getCachedBytes(1 << 16), StandardCharsets.UTF_8));
            tar.putArchiveEntry(entry);
        } else {
            if (content.getSize() > MAX_FILE) {
                throw new BadRequestException(files.getPathString() + " is too large");
            }
            entry = new TarArchiveEntry(files.getPathString());
            entry.setSize(content.getSize());
            entry.setMode(mode == FileMode.EXECUTABLE_FILE ? 0755 : 0644);
            tar.putArchiveEntry(entry);
            content.copyTo(tar);
        }
        tar.closeArchiveEntry();
    }

    /** Writes a whole repository, with its history, to {@code target}: what a person works in. */
    void copy(String url, String branch, Path target, UUID workspace) {
        Path directory = null;
        try {
            directory = Files.createTempDirectory("epi-git-");
            var command = with(Git.cloneRepository().setURI(url).setDirectory(directory.toFile()), url, workspace);
            if (!branch.isEmpty()) {
                command.setBranch(branch);
            }
            command.call().close(); // no token is stored in the repository
            pack(directory, target);
        } catch (GitAPIException e) {
            throw refused(url, e);
        } catch (IOException e) {
            throw new BadRequestException("Could not work with " + url + ": " + e.getMessage());
        } finally {
            if (directory != null) {
                FileSystemUtils.deleteRecursively(directory.toFile());
            }
        }
    }

    private static void pack(Path directory, Path target) throws IOException {
        try (OutputStream file = Files.newOutputStream(target);
                var tar = new TarArchiveOutputStream(new GZIPOutputStream(file), "UTF-8");
                Stream<Path> paths = Files.walk(directory)) { // does not follow links
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            for (Path path : (Iterable<Path>) paths.filter(path -> !path.equals(directory))::iterator) {
                String name = directory.relativize(path).toString().replace('\\', '/');
                if (Files.isSymbolicLink(path)) {
                    var link = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
                    link.setLinkName(Files.readSymbolicLink(path).toString());
                    tar.putArchiveEntry(link);
                } else if (Files.isDirectory(path)) {
                    tar.putArchiveEntry(new TarArchiveEntry(name + "/"));
                } else {
                    var entry = new TarArchiveEntry(name);
                    entry.setSize(Files.size(path));
                    entry.setMode(Files.isExecutable(path) ? 0755 : 0644);
                    tar.putArchiveEntry(entry);
                    Files.copy(path, tar);
                }
                tar.closeArchiveEntry();
            }
        }
    }

    /** Makes a commit from {@code patch} and pushes it as a new branch. Never changes a branch that exists. */
    void push(String url, String commit, byte[] patch, String branch, String message) {
        withCommit(url, commit, null, (git, base) -> {
            ObjectId result = commit(git.getRepository(), base, patch, message);
            var update = new RemoteRefUpdate(git.getRepository(), null, result, Constants.R_HEADS + branch, false, null,
                    ObjectId.zeroId());
            try (var transport = Transport.open(git.getRepository(), new URIish(url))) {
                transport.setCredentialsProvider(new Token(url, null));
                transport.setTimeout(TIMEOUT_SECONDS);
                PushResult answer = transport.push(NullProgressMonitor.INSTANCE, List.of(update));
                RemoteRefUpdate done = answer.getRemoteUpdate(Constants.R_HEADS + branch);
                switch (done.getStatus()) {
                    case OK, UP_TO_DATE -> { }
                    case REJECTED_REMOTE_CHANGED, REJECTED_NONFASTFORWARD ->
                            throw new BadRequestException("The branch " + branch + " exists already");
                    default -> throw new BadRequestException("The git server refused the branch: "
                            + Optional.ofNullable(done.getMessage()).orElse(done.getStatus().name()));
                }
            }
            return null;
        });
    }

    private static ObjectId commit(Repository repository, ObjectId base, byte[] patch, String message)
            throws IOException, GitAPIException {
        var changes = new Patch();
        changes.parse(new ByteArrayInputStream(patch));
        try (var commits = new RevWalk(repository); ObjectInserter objects = repository.newObjectInserter()) {
            PatchApplier.Result applied =
                    new PatchApplier(repository, commits.parseCommit(base).getTree(), objects).applyPatch(changes);
            if (!changes.getErrors().isEmpty() || !applied.getErrors().isEmpty()) {
                throw new BadRequestException("The changes could not be applied: "
                        + (applied.getErrors().isEmpty() ? changes.getErrors() : applied.getErrors()));
            }
            var author = new PersonIdent("Epi", "epi@localhost");
            var result = new CommitBuilder();
            result.setTreeId(applied.getTreeId());
            result.setParentId(base);
            result.setAuthor(author);
            result.setCommitter(author);
            result.setMessage(message);
            ObjectId id = objects.insert(result);
            objects.flush();
            return id;
        }
    }

    private interface Work {
        Void on(Git git, ObjectId commit) throws IOException, GitAPIException, URISyntaxException;
    }

    /** Fetches one commit without its history into a repository that is gone afterwards. */
    private void withCommit(String url, String commit, UUID workspace, Work work) {
        if (!COMMIT.matcher(commit).matches()) {
            throw new BadRequestException("'" + commit + "' is not a commit");
        }
        Path directory = null;
        try {
            directory = Files.createTempDirectory("epi-git-");
            try (Git git = Git.init().setBare(true).setDirectory(directory.toFile()).call()) {
                with(git.fetch().setRemote(url).setDepth(1).setRefSpecs(new RefSpec(commit + ":refs/epi/base")), url, workspace).call();
                work.on(git, ObjectId.fromString(commit));
            }
        } catch (GitAPIException e) {
            throw refused(url, e);
        } catch (IOException | URISyntaxException e) {
            throw new BadRequestException("Could not work with " + url + ": " + e.getMessage());
        } finally {
            if (directory != null) {
                FileSystemUtils.deleteRecursively(directory.toFile());
            }
        }
    }

    private <C extends TransportCommand<C, ?>> C with(C command, String url, UUID workspace) {
        return command.setTimeout(TIMEOUT_SECONDS).setCredentialsProvider(new Token(url, workspace));
    }

    private BadRequestException refused(String url, GitAPIException cause) {
        String host = URI.create(url).getHost();
        // Servers don't say whether a private repository exists.
        boolean noAccess = String.valueOf(cause.getMessage()).matches("(?is).*(auth|not found|not permitted).*");
        String message = "Could not reach " + url + ": " + cause.getMessage();
        return noAccess
                ? new BadRequestException(message + ". If it is private, add a line " + tokenName(String.valueOf(host)) + "=... to ~/.epi/secrets")
                : new UnreachableException(message);
    }

    /** Gives a git server its own token, and never to another server that it redirects to. */
    private final class Token extends CredentialsProvider {

        private final String host;
        private final UUID workspace;

        Token(String url, UUID workspace) {
            this.workspace = workspace;
            this.host = URI.create(url).getHost();
        }

        @Override
        public boolean isInteractive() {
            return false;
        }

        @Override
        public boolean supports(CredentialItem... items) {
            return true;
        }

        @Override
        public boolean get(URIish uri, CredentialItem... items) throws UnsupportedCredentialItem {
            if (host == null || !"https".equals(uri.getScheme()) || !host.equalsIgnoreCase(uri.getHost())) {
                return false;
            }
            Optional<String> token = secrets.find(tokenName(host), workspace);
            if (token.isEmpty()) {
                return false;
            }
            for (CredentialItem item : items) {
                switch (item) {
                    case CredentialItem.Username name -> name.setValue("x-access-token");
                    case CredentialItem.Password password -> password.setValue(token.get().toCharArray());
                    default -> {
                        return false;
                    }
                }
            }
            return true;
        }
    }
}
