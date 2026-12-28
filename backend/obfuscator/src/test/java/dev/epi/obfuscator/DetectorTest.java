package dev.epi.obfuscator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class DetectorTest {

    private final Detector detector = new Detector(List.of("correct horse battery staple", "short"));

    @Test
    void findsEveryPlantedValueThatItShould() throws IOException {
        for (String line : lines("found")) {
            assertThat(found(line)).as(line).containsExactly(planted(line));
        }
    }

    @Test
    void leavesOrdinaryTextAndCodeAlone() throws IOException {
        for (String line : lines("clean")) {
            assertThat(found(line)).as(line).isEmpty();
        }
    }

    /** The README repeats this number, so a change here must be a decision. */
    @Test
    void reportsTheMissRate() throws IOException {
        List<String> missed = lines("missed").stream().filter(line -> !found(line).contains(planted(line))).toList();
        int all = lines("found").size() + lines("missed").size();
        System.out.printf("Missed %d of %d planted values: %s%n", missed.size(), all, missed);
        assertThat(missed).hasSize(4);
        assertThat(all).isEqualTo(25);
    }

    private List<String> found(String line) {
        String text = line.replaceFirst("<<(?=[^<])", "").replaceFirst("(?<=[^>])>>", "");
        return detector.find(text).stream().map(finding -> text.substring(finding.start(), finding.end())).toList();
    }

    private static String planted(String line) {
        return line.substring(line.lastIndexOf("<<") + 2, line.indexOf(">>"));
    }

    private static List<String> lines(String section) throws IOException {
        try (var file = DetectorTest.class.getResourceAsStream("/planted.txt")) {
            String text = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            String part = text.substring(text.indexOf("\n[" + section + "]\n") + section.length() + 4);
            int end = part.indexOf("\n[");
            return (end < 0 ? part : part.substring(0, end)).lines().toList();
        }
    }
}
