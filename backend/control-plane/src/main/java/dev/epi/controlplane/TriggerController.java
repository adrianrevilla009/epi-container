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
class TriggerController {

    private final Triggers triggers;

    TriggerController(Triggers triggers) {
        this.triggers = triggers;
    }

    /** @param number of an issue or a pull request; null for a schedule */
    record Start(Long number) {}

    @GetMapping("/v1/triggers")
    List<Triggers.View> all() {
        return triggers.all();
    }

    @PutMapping("/v1/triggers/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@PathVariable String name, @RequestBody Triggers.Settings settings) throws IOException {
        triggers.save(name, settings);
    }

    @DeleteMapping("/v1/triggers/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        triggers.delete(name);
    }

    @PostMapping("/v1/triggers/{name}/start")
    @ResponseStatus(HttpStatus.CREATED)
    Run start(@PathVariable String name, @RequestBody Start start) throws IOException {
        return triggers.start(name, start.number());
    }

    @PostMapping("/v1/triggers/{name}/pause")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pause(@PathVariable String name) {
        triggers.pause(name);
    }

    @PostMapping("/v1/triggers/{name}/resume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resume(@PathVariable String name) {
        triggers.resume(name);
    }
}
