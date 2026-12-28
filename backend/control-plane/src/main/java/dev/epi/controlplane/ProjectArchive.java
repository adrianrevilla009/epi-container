package dev.epi.controlplane;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

/** Reads single files from an uploaded project. The archive is only ever unpacked inside a container. */
final class ProjectArchive {

    private static final long MAX_UNPACKED = 2L << 30;
    private static final int MAX_FILE = 1 << 20;

    private ProjectArchive() {}

    /** @return the wanted files that exist, as text */
    static Map<String, String> read(Path archive, Set<String> wanted) {
        Map<String, String> found = new HashMap<>();
        try (InputStream file = Files.newInputStream(archive);
                var tar = new TarArchiveInputStream(new GzipCompressorInputStream(file))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                String name = entry.getName().startsWith("./") ? entry.getName().substring(2) : entry.getName();
                if (tar.getBytesRead() > MAX_UNPACKED) {
                    throw new BadRequestException("The project is larger than 2 GB when unpacked");
                }
                if (wanted.contains(name) && entry.isFile()) {
                    byte[] content = tar.readNBytes(MAX_FILE + 1);
                    if (content.length > MAX_FILE) {
                        throw new BadRequestException(name + " is larger than 1 MB");
                    }
                    found.put(name, new String(content, StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            throw new BadRequestException("The project archive can't be read: " + e.getMessage());
        }
        return found;
    }
}
