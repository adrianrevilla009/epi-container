package dev.epi.runner.docker;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Knows which Docker versions have the fix for CVE-2024-29018. */
final class DockerVersion {

    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)");

    private DockerVersion() {}

    static boolean isSafe(String version) {
        Matcher matcher = VERSION.matcher(version == null ? "" : version);
        if (!matcher.find()) {
            return false;
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = Integer.parseInt(matcher.group(2));
        int patch = Integer.parseInt(matcher.group(3));
        return switch (major) {
            case 23 -> minor > 0 || patch >= 11;
            case 25 -> minor > 0 || patch >= 5;
            default -> major >= 26;
        };
    }
}
