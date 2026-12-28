package dev.epi.controlplane;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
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

    /**
     * Writes the files below a folder to {@code target}, as a {@code .tar} with names relative to that folder.
     *
     * @param folder empty for the whole project
     * @return a text that is the same only if the files are the same
     */
    static String copyFolder(Path archive, String folder, Path target) {
        String prefix = folder.isEmpty() ? "" : folder + "/";
        MessageDigest digest = sha256();
        try (InputStream file = Files.newInputStream(archive);
                var from = new TarArchiveInputStream(new GzipCompressorInputStream(file));
                var to = new TarArchiveOutputStream(Files.newOutputStream(target), "UTF-8")) {
            to.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            to.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            for (TarArchiveEntry entry = from.getNextEntry(); entry != null; entry = from.getNextEntry()) {
                if (!entry.getName().startsWith(prefix) || !(entry.isFile() || entry.isSymbolicLink())) {
                    continue;
                }
                String name = entry.getName().substring(prefix.length());
                var copy = new TarArchiveEntry(name, entry.isSymbolicLink() ? TarConstants.LF_SYMLINK : TarConstants.LF_NORMAL);
                copy.setMode(entry.getMode());
                copy.setLinkName(entry.getLinkName());
                copy.setSize(entry.getSize());
                to.putArchiveEntry(copy);
                String header = String.join("\0", name, entry.getLinkName(), entry.getMode() + "", entry.getSize() + "", "");
                digest.update(header.getBytes(StandardCharsets.UTF_8));
                from.transferTo(new DigestOutputStream(to, digest));
                to.closeArchiveEntry();
            }
        } catch (IOException e) {
            throw new BadRequestException("The project archive can't be read: " + e.getMessage());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
