package dev.epi.controlplane;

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

/** Models that a person runs themselves. */
@RestController
class ModelController {

    private final Models models;
    private final AiPrices prices;

    ModelController(Models models, AiPrices prices) {
        this.models = models;
        this.prices = prices;
    }

    record Settings(String url, String model, Integer context) {}

    @GetMapping("/v1/models")
    List<Models.Model> all() {
        return models.all();
    }

    /** What can be chosen besides them, for suggestions. Others of Claude's work too. */
    @GetMapping("/v1/models/claude")
    List<String> claude() {
        return prices.aiPrices().keySet().stream().sorted().toList();
    }

    @PutMapping("/v1/models/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void put(@PathVariable String name, @RequestBody Settings settings) {
        models.put(new Models.Model(name, settings.url(), settings.model(), settings.context() == null ? 64_000 : settings.context()));
    }

    @DeleteMapping("/v1/models/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        models.delete(name);
    }

    @PostMapping("/v1/models/{name}/test")
    Models.Answer test(@PathVariable String name) {
        return models.test(name);
    }
}
