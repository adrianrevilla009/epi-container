package dev.epi.controlplane;

import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers the gateway's questions. These answers contain real secrets, so they are only
 * given on {@link InternalPort}, which neither containers nor other computers can reach.
 */
@RestController
@RequestMapping(InternalPort.PATH)
class InternalController {

    private final Gateway gateway;

    InternalController(Gateway gateway) {
        this.gateway = gateway;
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
        Optional<String> key = gateway.authorizeAi(token, method, path);
        return key.isPresent()
                ? ResponseEntity.ok().header("X-Api-Key", key.get()).build()
                : ResponseEntity.status(HttpStatus.FORBIDDEN).body("Epi: this run may not make this AI request\n");
    }
}
