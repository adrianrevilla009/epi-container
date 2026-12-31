package dev.epi.controlplane;

import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SkillSourceController {

    private final SkillSources sources;

    SkillSourceController(SkillSources sources) {
        this.sources = sources;
    }

    record NewSource(String url, String branch) {}

    @GetMapping("/v1/skill-sources")
    List<SkillSources.View> all() {
        return sources.all();
    }

    @PutMapping("/v1/skill-sources/{name}")
    SkillSources.View put(@PathVariable String name, @RequestBody NewSource source) throws IOException {
        return sources.put(name, source.url(), source.branch());
    }

    /** Looks for a newer commit now, and not only when it is time. */
    @PostMapping("/v1/skill-sources/{name}/look")
    SkillSources.View look(@PathVariable String name) throws IOException {
        return sources.look(name);
    }

    @GetMapping("/v1/skill-sources/{name}/news")
    SkillSourceStore.News news(@PathVariable String name) {
        return sources.news(name);
    }

    /** @param commit of the news that the person has read; null for the newest */
    record Update(String commit) {}

    @PostMapping("/v1/skill-sources/{name}/update")
    SkillSources.View update(@PathVariable String name, @RequestBody(required = false) Update update) throws IOException {
        return sources.update(name, update == null ? null : update.commit());
    }

    @DeleteMapping("/v1/skill-sources/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        sources.delete(name);
    }
}
