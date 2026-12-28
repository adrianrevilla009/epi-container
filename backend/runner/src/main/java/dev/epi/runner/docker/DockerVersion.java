package dev.epi.runner.docker;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Knows which Docker versions can close a network completely. Version 28 can keep the computer's own
 * services out of a network, and has the fix for DNS lookups that got out (CVE-2024-29018).
 */
final class DockerVersion {

    static final int OLDEST = 28;

    private static final Pattern MAJOR = Pattern.compile("^(\\d+)\\.");

    private DockerVersion() {}

    static boolean isSafe(String version) {
        Matcher matcher = MAJOR.matcher(version == null ? "" : version);
        return matcher.find() && Integer.parseInt(matcher.group(1)) >= OLDEST;
    }
}
