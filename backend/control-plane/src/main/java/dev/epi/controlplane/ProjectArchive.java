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
import java.util.TreeMap;
import java.util.TreeSet;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

/** Reads single files from an uploaded project. The archive is only ever unpacked inside a container. */
final class ProjectArchive {

    private static final long MAX_UNPACKED = 2L << 30;
    private static final int MAX_FILE = 1 << 20;
    /** Together, for {@link #readFolders}. */
    private static final int MAX_FOLDERS = 10 << 20;

    private ProjectArchive() {}

    /** @return the wanted files that exist, as text */
    static Map<String, String> read(Path archive, Set<String> wanted) {
        Map<String, String> found = new HashMap<>();
        each(archive, (name, entry, tar) -> {
            if (wanted.contains(name) && entry.isFile()) {
                byte[] content = tar.readNBytes(MAX_FILE + 1);
                if (content.length > MAX_FILE) {
                    throw new BadRequestException(name + " is larger than 1 MB");
                }
                found.put(name, new String(content, StandardCharsets.UTF_8));
            }
        });
        return found;
    }

    /** @return the folders that have a file of this name, without those that are below another one. Empty for the top */
    static Set<String> foldersWith(Path archive, String file) {
        Set<String> all = new TreeSet<>();
        each(archive, (name, entry, tar) -> {
            if (entry.isFile() && !entry.isSymbolicLink() && ("/" + name).endsWith("/" + file)) {
                all.add(name.equals(file) ? "" : name.substring(0, name.length() - file.length() - 1));
            }
        });
        Set<String> found = new TreeSet<>(all);
        found.removeIf(folder -> !folder.isEmpty() && folderOf(folder, all) != null);
        return found;
    }

    /**
     * @param files by their name below the folder
     * @param problem why they were not read; or null
     */
    record Folder(Map<String, byte[]> files, String problem) {}

    /** @param folders none of them is below another one, except below the top */
    static Map<String, Folder> readFolders(Path archive, Set<String> folders) {
        Map<String, Folder> found = new TreeMap<>();
        Map<String, Integer> sizes = new HashMap<>();
        each(archive, (name, entry, tar) -> {
            String path = folders.contains("") ? "" : folderOf(name, folders);
            if (path == null || entry.isDirectory()) {
                return;
            }
            Folder folder = found.computeIfAbsent(path, any -> new Folder(new TreeMap<>(), null));
            if (folder.problem() != null) {
                return;
            }
            String file = path.isEmpty() ? name : name.substring(path.length() + 1);
            if (entry.isSymbolicLink() || !entry.isFile()) {
                found.put(path, new Folder(Map.of(), file + " is a link"));
                return;
            }
            byte[] content = tar.readNBytes(MAX_FILE + 1);
            if (sizes.merge(path, content.length, Integer::sum) > MAX_FILE) {
                found.put(path, new Folder(Map.of(), "its files have more than 1 MB together"));
                sizes.put(path, 0);
                return;
            }
            folder.files().put(file, content);
            if (sizes.values().stream().mapToLong(Integer::longValue).sum() > MAX_FOLDERS) {
                throw new BadRequestException("The skills in this repository have more than 10 MB together");
            }
        });
        return found;
    }

    /** @return the one of {@code folders} that is above {@code name}, except the top; or null */
    private static String folderOf(String name, Set<String> folders) {
        for (int end = name.lastIndexOf('/'); end > 0; end = name.lastIndexOf('/', end - 1)) {
            if (folders.contains(name.substring(0, end))) {
                return name.substring(0, end);
            }
        }
        return null;
    }

    private interface Reader {
        void read(String name, TarArchiveEntry entry, InputStream content) throws IOException;
    }

    private static void each(Path archive, Reader reader) {
        try (InputStream file = Files.newInputStream(archive);
                var tar = new TarArchiveInputStream(new GzipCompressorInputStream(file))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                if (tar.getBytesRead() > MAX_UNPACKED) {
                    throw new BadRequestException("The project is larger than 2 GB when unpacked");
                }
                reader.read(entry.getName().startsWith("./") ? entry.getName().substring(2) : entry.getName(), entry, tar);
            }
        } catch (IOException e) {
            throw new BadRequestException("The project archive can't be read: " + e.getMessage());
        }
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
