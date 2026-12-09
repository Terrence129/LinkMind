package com.linkmind.local;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/session")
public class LocalSessionController {
    private final LocalAccess access;

    public LocalSessionController(LocalAccess access) {
        this.access = access;
    }

    @GetMapping
    Map<String, String> current(HttpServletRequest request) {
        return Map.of("owner", access.requireOwner(request));
    }

    @GetMapping("/options")
    LoginOptions options(HttpServletRequest request) {
        return new LoginOptions(access.canQuickSignIn(request), access.hasPasswordLogin());
    }

    @PostMapping("/local")
    Map<String, String> quickSignIn(HttpServletRequest request) {
        return Map.of("owner", access.quickSignIn(request));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, String> signIn(HttpServletRequest request, @RequestBody Credentials credentials) {
        return Map.of("owner", access.signIn(request, credentials.username(), credentials.password()));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void signOut(HttpServletRequest request) {
        access.requireOwner(request);
        request.getSession(false).invalidate();
    }

    record LoginOptions(boolean quickLogin, boolean passwordLogin) {}

    record Credentials(String username, String password) {}
}
