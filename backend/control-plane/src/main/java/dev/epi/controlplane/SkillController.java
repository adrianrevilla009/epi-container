package dev.epi.controlplane;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SkillController {

    private final Skills skills;

    SkillController(Skills skills) {
        this.skills = skills;
    }

    /** The public skills that a person can tick for a machine. */
    @GetMapping("/v1/skills")
    List<Skills.Skill> all() {
        return skills.all();
    }
}
