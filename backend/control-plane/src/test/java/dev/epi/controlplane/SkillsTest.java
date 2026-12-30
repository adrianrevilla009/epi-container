package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class SkillsTest {

    private static final String GOOD = "---\nname: a-skill\ndescription: Use it for tests\n---\nDo `this`!\n";

    @Test
    void everySkillOfTheListCanBeOffered() throws IOException {
        var skills = new Skills(); // refuses to exist with one that can't be
        assertThat(skills.all()).hasSizeGreaterThan(700).allSatisfy(skill -> {
            assertThat(skill.group()).isNotBlank();
            assertThat(skill.description()).isNotBlank().hasSizeLessThan(120);
            assertThat(skill.licence()).isNotBlank();
            assertThat(skill.url()).matches("https://github\\.com/[\\w.-]+/[\\w.-]+/tree/[0-9a-f]{40}/.+");
            assertThat(skill.tokens()).isPositive();
            assertThat(skill.tokensInUse()).isPositive();
        });
    }

    @Test
    void placesOnlyWhatWasTicked() throws IOException {
        var skills = new Skills();
        List<String> names = skills.checked(List.of("grilling", "systematic-debugging", "grilling"));
        assertThat(names).containsExactly("systematic-debugging", "grilling");
        assertThatThrownBy(() -> skills.checked(List.of("gone"))).isInstanceOf(BadRequestException.class)
                .hasMessageContaining("no skill 'gone'");

        Skills.Ticked ticked = skills.ticked(names);
        assertThat(ticked.plugins()).containsExactly("/epi/files/skills/mattpocock", "/epi/files/skills/superpowers");
        assertThat(ticked.folders()).contains("/epi/files/skills/superpowers/skills");
        assertThat(ticked.files()).containsKeys("skills/superpowers/.claude-plugin/plugin.json", "skills/superpowers/LICENSE",
                "skills/superpowers/skills/systematic-debugging/SKILL.md", "skills/mattpocock/skills/grilling/SKILL.md")
                .doesNotContainKey("skills/superpowers/skills/test-driven-development/SKILL.md");
        assertThat(skills.ticked(List.of())).isEqualTo(Skills.Ticked.NONE);
        assertThat(skills.checked(null)).isEmpty();
    }

    @Test
    void refusesASkillThatDoesMoreThanGiveSomethingToRead() {
        assertThatThrownBy(() -> check(GOOD)).hasMessageContaining("checksum"); // all else is good
        assertThatThrownBy(() -> check(GOOD.replace("a-skill", "another"))).hasMessageContaining("another name");
        assertThatThrownBy(() -> check(GOOD.replace("name:", "allowed-tools: Bash\nname:"))).hasMessageContaining("allowed-tools");
        assertThatThrownBy(() -> check(GOOD.replace("name:", "\"hooks\": {}\nname:"))).hasMessageContaining("hooks");
        assertThatThrownBy(() -> check(GOOD + "Today is !`date`\n")).hasMessageContaining("carried out on loading");
        assertThatThrownBy(() -> check(GOOD + "```!\ndate\n```\n")).hasMessageContaining("carried out on loading");
        assertThatThrownBy(() -> check(GOOD + "a\u200bb")).hasMessageContaining("can't be seen");
        assertThatThrownBy(() -> check(GOOD + "\udb40\udc41")).hasMessageContaining("can't be seen");
        assertThatThrownBy(() -> check("Do this")).hasMessageContaining("does not begin with settings");
        assertThatThrownBy(() -> check(GOOD, Map.of("more.md", "!`date`"))).hasMessageContaining("more.md");
        assertThatThrownBy(() -> Skills.check("a-skill", "", Map.of("SKILL.md", GOOD.getBytes(StandardCharsets.UTF_8),
                "picture.png", new byte[] {(byte) 0x89, 'P', 'N', 'G'}))).hasMessageContaining("picture.png is not text");
        assertThatThrownBy(() -> Skills.check("a-skill", "", Map.of())).hasMessageContaining("no SKILL.md");
    }

    private static void check(String text) {
        check(text, Map.of());
    }

    private static void check(String text, Map<String, String> more) {
        Map<String, byte[]> files = new TreeMap<>(Map.of("SKILL.md", text.getBytes(StandardCharsets.UTF_8)));
        more.forEach((name, content) -> files.put(name, content.getBytes(StandardCharsets.UTF_8)));
        Skills.check("a-skill", "another checksum", files);
    }
}
