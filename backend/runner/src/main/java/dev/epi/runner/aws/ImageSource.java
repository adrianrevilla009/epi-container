package dev.epi.runner.aws;

import dev.epi.runner.ImageBuild;
import dev.epi.runner.RunnerException;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;

/**
 * Makes the .zip from which AWS builds an image: the project's own files and Dockerfile, with the
 * Epi agent added as the last step. AWS starts the image once and copies the running machine for
 * each container, so the agent must be the image's program and can't be added later as with Docker.
 */
final class ImageSource {

    /** Not a user that images define, so it owns nothing except what is created for it here. */
    private static final int USER = 10001;
    private static final int PORT = AwsRunner.AGENT_PORT;
    private static final String AGENT = ".epi-agent";
    private static final String ADD_AGENT = """

            USER 0
            COPY %1$s /epi/agent
            RUN mkdir -p /epi/files /home/epi /workspace && chown %2$d:%2$d /epi/files /home/epi /workspace
            ENV HOME=/home/epi
            WORKDIR /workspace
            HEALTHCHECK NONE
            ENTRYPOINT ["/epi/agent", "serve", "-listen", "0.0.0.0:%3$d", "-user", "%2$d", "-late-setup"%4$s]
            CMD []
            """;
    private static final Pattern FROM = Pattern.compile("(?im)^[ \\t]*FROM[ \\t].*$");

    private ImageSource() {}

    /** For a project that uses an image as it is. */
    static void write(String image, byte[] agent, Path target) throws IOException {
        try (var zip = new ZipArchiveOutputStream(target)) {
            add(zip, "Dockerfile", 0644, dockerfile("FROM " + image + "\n", null, null, false));
            add(zip, AGENT, 0755, agent);
        }
    }

    /** For a project with a Dockerfile. */
    static void write(ImageBuild build, byte[] agent, Path target) throws IOException {
        byte[] dockerfile = null;
        byte[] ignore = new byte[0];
        try (InputStream file = new BufferedInputStream(Files.newInputStream(build.context()));
                var tar = new TarArchiveInputStream(file);
                var zip = new ZipArchiveOutputStream(target)) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                if (entry.getName().equals(build.dockerfile())) {
                    dockerfile = tar.readAllBytes();
                    if (!build.dockerfile().equals("Dockerfile")) {
                        add(zip, entry.getName(), entry.getMode(), dockerfile);
                    }
                } else if (entry.getName().equals(".dockerignore")) {
                    ignore = tar.readAllBytes();
                } else if (entry.isSymbolicLink()) {
                    byte[] link = entry.getLinkName().getBytes(StandardCharsets.UTF_8);
                    add(zip, entry.getName(), UnixStat.LINK_FLAG | 0777, link);
                } else if (!entry.getName().equals("Dockerfile")) { // AWS wants the one to use in this place
                    var copy = new ZipArchiveEntry(entry.getName());
                    copy.setUnixMode(UnixStat.FILE_FLAG | entry.getMode() & 0777);
                    zip.putArchiveEntry(copy);
                    tar.transferTo((OutputStream) zip);
                    zip.closeArchiveEntry();
                }
            }
            if (dockerfile == null) {
                throw new RunnerException("The project has no " + build.dockerfile());
            }
            String text = new String(dockerfile, StandardCharsets.UTF_8);
            for (var argument : build.arguments().entrySet()) {
                text = withArgument(text, argument.getKey(), argument.getValue());
            }
            add(zip, "Dockerfile", 0644, dockerfile(text, build.target(), build.proxy(), build.root()));
            var ignored = new ByteArrayOutputStream();
            ignored.writeBytes(ignore);
            ignored.writeBytes(("\n!" + AGENT + "\n").getBytes(StandardCharsets.UTF_8));
            add(zip, ".dockerignore", 0644, ignored.toByteArray());
            add(zip, AGENT, 0755, agent);
        }
    }

    private static byte[] dockerfile(String text, String target, String proxy, boolean root) {
        if (proxy != null) {
            // AWS has no build arguments. The run's token stays in the image, but stops working when the run ends.
            String lines = String.join("", List.of("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy").stream()
                    .map(name -> "\nARG " + name + "=" + quoted(proxy)).toList());
            text = FROM.matcher(text).replaceAll(match -> Matcher.quoteReplacement(match.group() + lines));
        }
        String stage = target == null ? "" : "\nFROM " + target + "\n";
        String agent = ADD_AGENT.formatted(AGENT, USER, PORT, root ? ", \"-keep-privileges\"" : "");
        return (text + "\n" + stage + agent).getBytes(StandardCharsets.UTF_8);
    }

    /** Gives an ARG another default value, because AWS has no build arguments. */
    static String withArgument(String dockerfile, String name, String value) {
        return Pattern.compile("(?im)^[ \\t]*ARG[ \\t]+" + Pattern.quote(name) + "(=.*)?[ \\t]*$").matcher(dockerfile)
                .replaceAll(Matcher.quoteReplacement("ARG " + name + "=" + quoted(value)));
    }

    private static String quoted(String value) {
        if (value.indexOf('\n') >= 0) {
            throw new RunnerException("Build arguments with more than one line are not supported on AWS");
        }
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + '"';
    }

    private static void add(ZipArchiveOutputStream zip, String name, int mode, byte[] content) throws IOException {
        var entry = new ZipArchiveEntry(name);
        entry.setUnixMode((mode & UnixStat.LINK_FLAG) == UnixStat.LINK_FLAG ? mode : UnixStat.FILE_FLAG | mode & 0777);
        entry.setSize(content.length);
        zip.putArchiveEntry(entry);
        zip.write(content);
        zip.closeArchiveEntry();
    }
}
