package dev.epi.controlplane;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a person decides about a machine. The rest is in its repository.
 *
 * @param branch empty for the default branch
 * @param root whether it has root and Docker. Only a person says so, never the repository
 * @param model what the AI programs start with; empty for their own default. One of the person's own models means
 *        that only those can be used
 * @param skills the names of the public skills that the AI programs get, see {@link Skills}
 * @param tools the programs that are installed for it, see {@link Tools}
 * @param idleSeconds how long it may be idle before it is stopped
 */
record MachineSettings(String url, String branch, String runner, Long idleSeconds, Boolean root, String model,
        List<String> skills, List<String> tools) {

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Duration SHORTEST_IDLE = Duration.ofSeconds(10);
    private static final Duration LONGEST_IDLE = Duration.ofDays(7);

    /** @return the same with defaults for what is null */
    MachineSettings checked(Set<String> runners, Models models, Skills knownSkills, Tools knownTools) {
        if (url == null || url.isBlank()) {
            throw new BadRequestException("url is required");
        }
        String where = runner == null ? "local" : runner;
        if (!runners.contains(where)) {
            throw new BadRequestException("There is no runner '" + where + "'. Available: " + String.join(", ", runners));
        }
        long idle = idleSeconds == null ? 30 * 60 : idleSeconds;
        if (idle < SHORTEST_IDLE.toSeconds() || idle > LONGEST_IDLE.toSeconds()) {
            throw new BadRequestException("The idle time must be between " + SHORTEST_IDLE.toSeconds() + " seconds and "
                    + LONGEST_IDLE.toDays() + " days");
        }
        return new MachineSettings(GitServer.checked(url), branch == null ? "" : branch.strip(), where, idle,
                Boolean.TRUE.equals(root), models.checkedChoice(model), knownSkills.checked(skills),
                knownTools.checked(tools));
    }

    static String checkedName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new BadRequestException("A name has up to 40 small letters, digits and '-', and starts with no '-'");
        }
        return name;
    }
}
