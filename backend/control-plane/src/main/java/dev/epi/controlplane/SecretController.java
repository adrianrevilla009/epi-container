package dev.epi.controlplane;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The vault. Values only go in: the answers have names. */
@RestController
class SecretController {

    private final Vault vault;
    private final Workspaces workspaces;

    SecretController(Vault vault, Workspaces workspaces) {
        this.vault = vault;
        this.workspaces = workspaces;
    }

    record NewSecret(String workspace, String name, String value) {}

    @GetMapping("/v1/secrets")
    List<Vault.Entry> list(@RequestParam(required = false) String workspace) {
        return vault.list(id(workspace));
    }

    @PutMapping("/v1/secrets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void put(@RequestBody NewSecret secret) {
        vault.put(id(secret.workspace()), secret.name(), secret.value());
    }

    @DeleteMapping("/v1/secrets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@RequestParam(required = false) String workspace, @RequestParam String name) {
        vault.delete(id(workspace), name);
    }

    /** @return null for the secrets that are for all */
    private UUID id(String workspace) {
        return workspace == null ? null : workspaces.id(workspace);
    }
}
