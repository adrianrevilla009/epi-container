package dev.epi.controlplane;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class SessionController {

    private final Sessions sessions;

    SessionController(Sessions sessions) {
        this.sessions = sessions;
    }

    record Code(String code) {}

    record Session(String session) {}

    /** The only call that needs no token. See {@link ApiToken}. */
    @PostMapping(ApiToken.LOGIN)
    Session login(@RequestBody Code code) {
        return sessions.redeem(code.code() == null ? "" : code.code()).map(Session::new)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    @PostMapping("/v1/login-codes")
    Code createCode() {
        return new Code(sessions.createCode());
    }

    @PostMapping("/v1/session")
    Session create() {
        return new Session(sessions.create());
    }

    @DeleteMapping("/v1/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void end(@RequestHeader("Authorization") String authorization) {
        sessions.end(authorization.substring(ApiToken.SCHEME.length()));
    }
}
