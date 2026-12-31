package dev.epi.controlplane;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.EditList;
import org.eclipse.jgit.diff.HistogramDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;

/** What another commit changes in the skills of a source, for a person to read before they take it over. */
final class SkillChanges {

    enum Kind { ADDED, CHANGED, REMOVED }

    /**
     * @param name with the source
     * @param reason why it can't be offered any more; null if it is just gone, and for the other kinds
     * @param diff in the form of git, between the copies that Epi has or would have
     */
    record Change(String name, Kind kind, String reason, String diff) {}

    private SkillChanges() {}

    /**
     * @param before the files of each skill, by the skill's name with the source
     * @param reasons why skills are left out now, by the same names
     */
    static List<Change> between(Map<String, Map<String, String>> before, Map<String, Map<String, String>> after,
            Map<String, String> reasons) {
        var names = new TreeSet<>(before.keySet());
        names.addAll(after.keySet());
        List<Change> changes = new ArrayList<>();
        for (String name : names) {
            Map<String, String> old = before.getOrDefault(name, Map.of());
            Map<String, String> now = after.getOrDefault(name, Map.of());
            if (!old.equals(now)) {
                Kind kind = old.isEmpty() ? Kind.ADDED : now.isEmpty() ? Kind.REMOVED : Kind.CHANGED;
                changes.add(new Change(name, kind, kind == Kind.REMOVED ? reasons.get(name) : null, diff(old, now)));
            }
        }
        return changes;
    }

    private static String diff(Map<String, String> before, Map<String, String> after) {
        var files = new TreeSet<>(before.keySet());
        files.addAll(after.keySet());
        var out = new ByteArrayOutputStream();
        try (var formatter = new DiffFormatter(out)) {
            for (String file : files) {
                String old = before.get(file);
                String now = after.get(file);
                if (old != null && old.equals(now)) {
                    continue;
                }
                String what = old == null ? "new file " : now == null ? "removed file " : "";
                out.writeBytes(("diff " + what + file + "\n").getBytes(StandardCharsets.UTF_8));
                RawText from = text(old);
                RawText to = text(now);
                EditList edits = new HistogramDiff().diff(RawTextComparator.DEFAULT, from, to);
                formatter.format(edits, from, to);
                formatter.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static RawText text(String content) {
        return new RawText((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
    }
}
