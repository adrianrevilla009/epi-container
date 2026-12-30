package dev.epi.controlplane;

import dev.epi.runner.RunnerException;
import dev.epi.schema.DevContainer;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Dev container features: folders with an {@code install.sh}, from the project itself or from a registry.
 * The backend fetches them and writes the Dockerfile that installs them. Their scripts then run in the
 * image build, with the same limits and the same closed network as the project's own commands.
 *
 * <p>Features that need more rights than a container of Epi's has are refused.
 */
@Component
class Features {

    /** Where the files of a build's features go, inside its context. */
    static final String FOLDER = ".epi-features/";

    /**
     * For a machine whose owner gave it root: sudo and Docker, and an entry for the machine's user, without
     * which sudo does not know it.
     */
    private static final String ROOT_AND_DOCKER = """
            RUN command -v apt-get >/dev/null || { echo "Root and Docker need a Debian or Ubuntu image" >&2; exit 1; }
            RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \\
                sudo docker.io iptables \\
                && { apt-get install -y --no-install-recommends docker-compose-v2 docker-buildx \\
                    || apt-get install -y --no-install-recommends docker-compose; } && rm -rf /var/lib/apt/lists/*
            RUN { getent passwd 10001 >/dev/null || echo "epi:x:10001:10001::/home/epi:/bin/bash" >>/etc/passwd; } \\
                && { getent group 10001 >/dev/null || echo "epi:x:10001:" >>/etc/group; } \\
                && echo "$(getent passwd 10001 | cut -d: -f1):*:19000:0:99999:7:::" >>/etc/shadow \\
                && printf '#10001 ALL=(ALL:ALL) NOPASSWD: ALL\\nDefaults !env_reset\\n' >/etc/sudoers.d/epi \\
                && chmod 440 /etc/sudoers.d/epi
            """;

    /** What an install.sh gets as its variables. */
    private static final String OPTIONS = "devcontainer-features.env";
    private static final int LARGEST = 20 * 1024 * 1024;
    private static final int MOST = 30;
    private static final Pattern REFERENCE = Pattern.compile(
            "([a-z0-9.-]+(?::\\d+)?)/([a-z0-9._-]+(?:/[a-z0-9._-]+)*)(?::([A-Za-z0-9._-]+)|@(sha256:[0-9a-f]{64}))?");
    private static final Pattern LOCAL = Pattern.compile("\\./([A-Za-z0-9_-]+)/?");
    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Set<String> registries;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    /** @param registries the hosts that features may be fetched from, because the backend fetches them itself */
    Features(@Value("${epi.feature-registries:ghcr.io}") Set<String> registries) {
        this.registries = registries;
    }

    private record File(byte[] content, int mode) {}

    private record Fetched(DevContainer.Feature wanted, JsonNode metadata, Map<String, File> files) {

        String name() {
            return wanted.reference().replaceFirst("(@sha256)?:[^/]*$", "");
        }
    }

    /**
     * Adds the features to a build's context.
     *
     * @param context the files of the build so far, as a {@code .tar}; it gets the features' files and a Dockerfile
     * @param project the project's files, as a {@code .tar.gz}, for features that are part of it
     * @param image the image to start from, or null to continue the Dockerfile
     * @param dockerfile the project's Dockerfile in the context, or null if there is an image
     * @param tools what a person ticked, which comes last, so that it wins over the image's own
     * @return the name of the new Dockerfile in the context, and a hash of everything that was added
     */
    Added add(List<DevContainer.Feature> features, Path context, Path project, String image, String dockerfile,
            String target, boolean root, List<Tools.Installed> tools) {
        var all = new LinkedHashMap<String, Fetched>();
        features.forEach(feature -> fetch(feature, project, all, new ArrayList<>()));
        List<Fetched> ordered = inOrder(all);
        var added = new TreeMap<String, File>();
        var text = new StringBuilder();
        try {
            Map<String, File> old = entries(Files.newInputStream(context), "");
            if (image != null) {
                text.append("FROM ").append(image).append('\n');
            } else {
                File original = old.get(dockerfile);
                if (original == null) {
                    throw new RunnerException("The project has no " + dockerfile);
                }
                text.append(new String(original.content(), StandardCharsets.UTF_8)).append('\n');
                if (target != null) {
                    text.append("FROM ").append(target).append('\n');
                }
            }
            text.append("USER root\n");
            if (root) {
                text.append(ROOT_AND_DOCKER);
            }
            for (int i = 0; i < ordered.size(); i++) {
                Fetched feature = ordered.get(i);
                String number = String.valueOf(i);
                for (var variable : feature.metadata().path("containerEnv").properties()) {
                    text.append(environment(variable.getKey(), variable.getValue().asString("")));
                }
                feature.files().forEach((name, file) -> added.put(FOLDER + number + "/" + name, file));
                added.put(FOLDER + number + "/" + OPTIONS, new File(options(feature), 0600));
                text.append(install(number));
            }
            for (int i = 0; i < tools.size(); i++) {
                String number = "tool-" + i;
                tools.get(i).environment().forEach((name, value) -> text.append(environment(name, value)));
                tools.get(i).files().forEach((name, content) ->
                        added.put(FOLDER + number + "/" + name, new File(content, 0644)));
                text.append(install(number));
            }
            String name = FOLDER + "Dockerfile";
            added.put(name, new File(text.toString().getBytes(StandardCharsets.UTF_8), 0644));
            File ignore = old.remove(".dockerignore");
            if (ignore != null) {
                added.put(".dockerignore", new File((new String(ignore.content(), StandardCharsets.UTF_8)
                        + "\n!.epi-features\n!.epi-features/**\n").getBytes(StandardCharsets.UTF_8), 0644));
            }
            rewrite(context, added);
            var digest = ProjectArchive.sha256();
            added.forEach((path, file) -> {
                digest.update((path + "\0" + file.mode() + "\0" + file.content().length + "\0")
                        .getBytes(StandardCharsets.UTF_8));
                digest.update(file.content());
            });
            return new Added(name, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            throw new RunnerException("Could not add the features to the image", e);
        }
    }

    /** The lines that install what is in one folder. */
    private static String install(String number) {
        String place = "/tmp/epi-features/" + number;
        return "COPY " + FOLDER + number + "/ " + place + "/\nRUN cd " + place + " && chmod +x install.sh && set -a && . ./"
                + OPTIONS + " && set +a && ./install.sh && rm -rf " + place + "\n";
    }

    record Added(String dockerfile, String hash) {}

    private void fetch(DevContainer.Feature wanted, Path project, Map<String, Fetched> all, List<String> because) {
        String reference = wanted.reference();
        if (all.containsKey(reference)) {
            return;
        }
        if (because.contains(reference) || all.size() + because.size() >= MOST) {
            throw new RunnerException("The features depend on each other in a circle, or are more than " + MOST);
        }
        try {
            Matcher local = LOCAL.matcher(reference);
            Map<String, File> files = local.matches()
                    ? entries(new GzipCompressorInputStream(Files.newInputStream(project)),
                            ".devcontainer/" + local.group(1) + "/")
                    : download(reference);
            if (!files.containsKey("devcontainer-feature.json") || !files.containsKey("install.sh")) {
                throw new RunnerException(reference + " is not a feature: it needs devcontainer-feature.json and install.sh");
            }
            JsonNode metadata = JSON.readTree(files.get("devcontainer-feature.json").content());
            check(reference, metadata);
            because.add(reference);
            metadata.path("dependsOn").forEachEntry((other, options) -> {
                var given = new TreeMap<String, String>();
                options.forEachEntry((name, value) -> given.put(name, value.asString("")));
                fetch(new DevContainer.Feature(other, given), project, all, because);
            });
            because.remove(reference);
            all.put(reference, new Fetched(wanted, metadata, files));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RunnerException("Could not fetch the feature " + reference + ": " + e.getMessage(), e);
        }
    }

    private static void check(String reference, JsonNode metadata) {
        for (String name : List.of("privileged", "capAdd", "securityOpt", "mounts", "entrypoint")) {
            JsonNode value = metadata.path(name);
            if (!value.isMissingNode() && !(value.isBoolean() && !value.asBoolean())
                    && !(value.isContainer() && value.isEmpty())) {
                throw new RunnerException("The feature " + reference + " needs '" + name
                        + "', which Epi does not give to containers");
            }
        }
        for (String name : List.of("onCreateCommand", "updateContentCommand", "postCreateCommand",
                "postStartCommand")) {
            if (metadata.has(name)) {
                throw new RunnerException("The feature " + reference + " has a '" + name + "', which is not supported yet");
            }
        }
    }

    /** Dependencies first, then what a feature asks to come after, and otherwise as the file names them. */
    private static List<Fetched> inOrder(Map<String, Fetched> all) {
        var left = new ArrayList<>(all.values());
        var ordered = new ArrayList<Fetched>();
        while (!left.isEmpty()) {
            Fetched next = left.stream().filter(feature -> left.stream().noneMatch(other -> other != feature
                    && (feature.metadata().path("dependsOn").has(other.wanted().reference())
                            || after(feature, other))))
                    .findFirst()
                    // installsAfter is only a wish, so a circle of wishes is not an error.
                    .orElse(left.getFirst());
            left.remove(next);
            ordered.add(next);
        }
        return ordered;
    }

    private static boolean after(Fetched feature, Fetched other) {
        for (JsonNode name : feature.metadata().path("installsAfter")) {
            if (name.asString("").equals(other.name())) {
                return true;
            }
        }
        return false;
    }

    private static String environment(String name, String value) {
        if (!VARIABLE.matcher(name).matches() || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new RunnerException("A feature sets a variable that can't be used: " + name);
        }
        return "ENV " + name + "=\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n";
    }

    /** What install.sh reads: each option, given or by default, and who the container is for. */
    private static byte[] options(Fetched feature) {
        var values = new LinkedHashMap<String, String>();
        feature.metadata().path("options").forEachEntry((name, option) -> values.put(name,
                option.path("default").asString("")));
        values.putAll(feature.wanted().options());
        var text = new StringBuilder("_CONTAINER_USER=root\n_REMOTE_USER=root\n"
                + "_CONTAINER_USER_HOME=/root\n_REMOTE_USER_HOME=/root\n");
        values.forEach((name, value) -> {
            String variable = name.replaceAll("[^A-Za-z0-9_]", "_").replaceAll("^[0-9_]+", "_").toUpperCase(Locale.ROOT);
            if (VARIABLE.matcher(variable).matches()) {
                text.append(variable).append("='").append(value.replace("'", "'\\''")).append("'\n");
            }
        });
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, File> download(String reference) throws IOException, InterruptedException {
        Matcher parts = REFERENCE.matcher(reference);
        if (!parts.matches() || reference.contains("..")) {
            throw new RunnerException(reference + " is not a feature's address, such as ghcr.io/devcontainers/features/node:1");
        }
        String registry = parts.group(1);
        if (!registries.contains(registry)) {
            throw new RunnerException("Features are only fetched from " + String.join(", ", registries) + ", not from "
                    + registry);
        }
        String base = (registry.startsWith("localhost") ? "http://" : "https://") + registry + "/v2/" + parts.group(2);
        String version = parts.group(4) != null ? parts.group(4) : parts.group(3) != null ? parts.group(3) : "latest";
        var token = new String[1];
        JsonNode manifest = JSON.readTree(get(URI.create(base + "/manifests/" + version), token));
        String digest = manifest.path("layers").path(0).path("digest").asString("");
        if (!digest.matches("sha256:[0-9a-f]{64}")) {
            throw new RunnerException(reference + " is not a feature in this registry");
        }
        byte[] layer = get(URI.create(base + "/blobs/" + digest), token);
        MessageDigest sha = ProjectArchive.sha256();
        sha.update(layer);
        if (!digest.equals("sha256:" + HexFormat.of().formatHex(sha.digest()))) {
            throw new RunnerException("The download of " + reference + " is damaged");
        }
        boolean zipped = layer.length > 2 && layer[0] == 0x1f && layer[1] == (byte) 0x8b;
        InputStream bytes = new ByteArrayInputStream(layer);
        return entries(zipped ? new GzipCompressorInputStream(bytes) : bytes, "");
    }

    /**
     * @param token the registry's token for reading, filled in when it asks for one, as public registries do
     *        for everyone
     */
    private byte[] get(URI address, String[] token) throws IOException, InterruptedException {
        URI next = address;
        for (int tries = 0; tries < 4; tries++) {
            var request = HttpRequest.newBuilder(next).timeout(Duration.ofMinutes(1))
                    .header("Accept", "application/vnd.oci.image.manifest.v1+json");
            // Not for the storage that a registry sends us on to.
            if (token[0] != null && next.getAuthority().equals(address.getAuthority())) {
                request.header("Authorization", "Bearer " + token[0]);
            }
            var answer = http.send(request.build(), BodyHandlers.ofInputStream());
            try (InputStream body = answer.body()) {
                int status = answer.statusCode();
                if (status == 200) {
                    return limited(body);
                } else if (status == 401 && token[0] == null) {
                    token[0] = token(address, answer.headers().firstValue("WWW-Authenticate").orElse(""));
                } else if (status / 100 == 3) {
                    next = next.resolve(answer.headers().firstValue("Location").orElseThrow(
                            () -> new IOException("a redirect to nowhere")));
                    if (!next.getScheme().equals("https") && !next.getScheme().equals(address.getScheme())) {
                        throw new IOException("a redirect to " + next.getScheme());
                    }
                } else {
                    throw new IOException(address.getHost() + " answered " + status);
                }
            }
        }
        throw new IOException(address.getHost() + " keeps asking again");
    }

    private String token(URI address, String challenge) throws IOException, InterruptedException {
        var values = new TreeMap<String, String>();
        Pattern.compile("(\\w+)=\"([^\"]*)\"").matcher(challenge).results()
                .forEach(found -> values.put(found.group(1), found.group(2)));
        URI realm = URI.create(values.getOrDefault("realm", ""));
        if (!address.getAuthority().equals(realm.getAuthority())) {
            throw new IOException(address.getHost() + " did not say where to get a token");
        }
        URI asked = URI.create(realm + "?service=" + java.net.URLEncoder.encode(
                values.getOrDefault("service", ""), StandardCharsets.UTF_8) + "&scope=" + java.net.URLEncoder.encode(
                values.getOrDefault("scope", ""), StandardCharsets.UTF_8));
        var answer = http.send(HttpRequest.newBuilder(asked).timeout(Duration.ofMinutes(1)).build(),
                BodyHandlers.ofInputStream());
        try (InputStream body = answer.body()) {
            return JSON.readTree(limited(body)).path("token").asString("");
        }
    }

    private static byte[] limited(InputStream from) throws IOException {
        byte[] content = from.readNBytes(LARGEST + 1);
        if (content.length > LARGEST) {
            throw new IOException("it is larger than " + LARGEST / 1024 / 1024 + " MB");
        }
        return content;
    }

    /** The files under a folder of a tar, by their names inside it. Links and names that lead out are left out. */
    private static Map<String, File> entries(InputStream archive, String folder) throws IOException {
        var files = new LinkedHashMap<String, File>();
        long size = 0;
        try (var tar = new TarArchiveInputStream(new BufferedInputStream(archive))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                String name = entry.getName().replaceFirst("^\\./", "");
                if (!entry.isFile() || !name.startsWith(folder) || name.startsWith("/")
                        || List.of(name.split("/")).contains("..")) {
                    continue;
                }
                // A build's context can be large; only a feature's own files have a limit.
                byte[] content = folder.isEmpty() ? tar.readAllBytes() : limited(tar);
                size += content.length;
                if (!folder.isEmpty() && size > LARGEST) {
                    throw new IOException("the feature is larger than " + LARGEST / 1024 / 1024 + " MB");
                }
                files.put(name.substring(folder.length()), new File(content, entry.getMode() & 0777));
            }
        }
        return files;
    }

    /** Copies the context, links included, and puts the added files in place of those with the same name. */
    private static void rewrite(Path context, Map<String, File> added) throws IOException {
        Path copy = Files.createTempFile("epi-image-", ".tar");
        try {
            try (var from = new TarArchiveInputStream(new BufferedInputStream(Files.newInputStream(context)));
                    var to = new TarArchiveOutputStream(Files.newOutputStream(copy), "UTF-8")) {
                to.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                to.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                for (TarArchiveEntry entry = from.getNextEntry(); entry != null; entry = from.getNextEntry()) {
                    if (!added.containsKey(entry.getName()) && !entry.getName().startsWith(FOLDER)) {
                        to.putArchiveEntry(entry);
                        from.transferTo(to);
                        to.closeArchiveEntry();
                    }
                }
                for (var file : added.entrySet()) {
                    var entry = new TarArchiveEntry(file.getKey());
                    entry.setMode(file.getValue().mode());
                    entry.setSize(file.getValue().content().length);
                    to.putArchiveEntry(entry);
                    to.write(file.getValue().content());
                    to.closeArchiveEntry();
                }
            }
            Files.move(copy, context, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(copy);
        }
    }
}
