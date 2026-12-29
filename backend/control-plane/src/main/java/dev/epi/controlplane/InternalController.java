package dev.epi.controlplane;

import java.util.Map;
import org.springframework.web.bind.annotation.RequestParam;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers the gateway's questions. These answers contain real secrets, so they are only
 * given on {@link InternalPort}, which neither containers nor other computers can reach.
 */
@RestController
@RequestMapping(InternalPort.PATH)
class InternalController {

    private final Gateway gateway;
    private final Audit audit;
    private final Telemetry telemetry;

    InternalController(Gateway gateway, Audit audit, Telemetry telemetry) {
        this.gateway = gateway;
        this.audit = audit;
        this.telemetry = telemetry;
    }

    record HostRequest(String token, String host, int port) {}

    @PostMapping("proxy/authorize")
    Gateway.HostDecision authorizeHost(@RequestBody HostRequest request) {
        return gateway.authorizeHost(request.token(), request.host(), request.port());
    }

    /** For Traefik's ForwardAuth, which puts the key from the answer into the AI request. */
    @GetMapping("ai/authorize")
    ResponseEntity<String> authorizeAi(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, defaultValue = "") String authorization,
            @RequestHeader(name = "X-Api-Key", defaultValue = "") String apiKey,
            @RequestHeader("X-Forwarded-Method") String method,
            @RequestHeader("X-Forwarded-Uri") String path) {
        String token = authorization.startsWith("Bearer ") ? authorization.substring("Bearer ".length()) : apiKey;
        Optional<Gateway.AiAccess> access = gateway.authorizeAi(token, method, path);
        return access.isPresent()
                ? ResponseEntity.ok()
                        .header("X-Api-Key", access.get().key())
                        .header("X-Epi-Run", access.get().run().toString())
                        .build()
                : ResponseEntity.status(HttpStatus.FORBIDDEN).body("Epi: this run may not make this AI request\n");
    }

    /** Only the obfuscator asks: the internal port is not reachable from a run's container. */
    @GetMapping("ai/secrets")
    List<String> vaultValues(@RequestParam UUID run) {
        return gateway.vaultValues(run);
    }

    record Used(UUID run, String model, long input, long output, long cacheWrite, long cacheWriteHour, long cacheRead) {}

    /** The obfuscation service says what an answer of the AI provider counted. */
    @PostMapping("ai/usage")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recordUsage(@RequestBody Used used) {
        telemetry.record(used.run(), used.model(), new AiPrices.Tokens(
                used.input(), used.output(), used.cacheWrite(), used.cacheWriteHour(), used.cacheRead()));
    }

    record Warnings(UUID run, Map<String, Integer> signs, boolean blocked) {}

    /** It also says if a request shows signs of a prompt injection. */
    @PostMapping("ai/warnings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recordWarnings(@RequestBody Warnings warnings) {
        warnings.signs().keySet().forEach(sign ->
                audit.record(warnings.run(), Audit.Kind.WARNING,
                        "Possible prompt injection: " + sign, !warnings.blocked()));
    }

    record HiddenValues(UUID run, Map<String, Integer> hidden) {}

    /** The obfuscation service says how many values of each kind it hid in an AI request. */
    @PostMapping("ai/hidden")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recordHidden(@RequestBody HiddenValues values) {
        values.hidden().keySet().forEach(kind ->
                audit.record(values.run(), Audit.Kind.HIDDEN, kind + " in an AI request", true));
    }
}
