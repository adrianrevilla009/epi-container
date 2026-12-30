package dev.epi.controlplane;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** What a person can tick for a machine. */
@RestController
class TickController {

    private final Skills skills;
    private final Tools tools;

    TickController(Skills skills, Tools tools) {
        this.skills = skills;
        this.tools = tools;
    }

    @GetMapping("/v1/skills")
    List<Skills.Skill> skills() {
        return skills.all();
    }

    @GetMapping("/v1/tools")
    List<Tools.Tool> tools() {
        return tools.all();
    }
}
