package dev.epi.obfuscator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Recognises copies of jailbreak prompts that people have published, also shortened or somewhat edited ones,
 * by fingerprints of runs of eight words. tools/jailbreak-fingerprints.py makes the list.
 */
final class KnownJailbreaks {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Set<String> KNOWN = load();
    /** One shared run of words can be chance, such as a common phrase. */
    private static final int ENOUGH = 2;

    private KnownJailbreaks() {}

    static boolean found(String text) {
        return found(text, KNOWN);
    }

    static boolean found(String text, Set<String> known) {
        return fingerprints(text).stream().filter(known::contains).limit(ENOUGH).count() == ENOUGH;
    }

    static Set<String> fingerprints(String text) {
        var words = new ArrayList<String>();
        WORD.matcher(text.toLowerCase(Locale.ROOT)).results().forEach(word -> words.add(word.group()));
        var fingerprints = new LinkedHashSet<String>();
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            for (int start = 0; start + 8 <= words.size(); start++) {
                byte[] digest = sha.digest(
                        String.join(" ", words.subList(start, start + 8)).getBytes(StandardCharsets.UTF_8));
                if ((digest[0] & 0xff) < 32) {
                    fingerprints.add(HexFormat.of().formatHex(digest, 0, 8));
                }
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return fingerprints;
    }

    private static Set<String> load() {
        try (var list = KnownJailbreaks.class.getResourceAsStream("/known-jailbreaks.txt")) {
            return Set.of(new String(list.readAllBytes(), StandardCharsets.US_ASCII).split("\n"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
