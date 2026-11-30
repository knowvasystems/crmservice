package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    public record LoginRequest(String email, String password) {
    }

    private final AuthService auth;
    private final CurrentUser currentUser;

    public AuthController(AuthService auth, CurrentUser currentUser) {
        this.auth = auth;
        this.currentUser = currentUser;
    }

    /** Public: email and password in, a 30-minute token out */
    @PostMapping("/login")
    public ResponseEntity<Object> login(@RequestBody LoginRequest body) {
        if (body == null || body.email() == null || body.password() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "email_and_password_required"));
        }
        AuthService.Session session = auth.login(body.email(), body.password());
        return ResponseEntity.ok(Map.of(
                "accessToken", session.accessToken(),
                "expiresAt", session.expiresAt().toString(),
                "user", session.user()));
    }

    /** A fresh token while the user is active, so the web app keeps the session during the day */
    @PostMapping("/refresh")
    public ResponseEntity<Object> refresh(Principal principal) {
        UserRef caller = currentUser.require(principal);
        AuthService.Session session = auth.refresh(caller);
        return ResponseEntity.ok(Map.of(
                "accessToken", session.accessToken(),
                "expiresAt", session.expiresAt().toString(),
                "user", session.user()));
    }

    @GetMapping("/me")
    public ResponseEntity<Object> me(Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(auth.me(caller));
    }

    public record ThemeRequest(String theme) {
    }

    /** Your own theme (docs/plans/13-themes.md): system, indigo, teal or forest */
    @PutMapping("/theme")
    public ResponseEntity<Void> theme(@RequestBody ThemeRequest body, Principal principal) {
        auth.setTheme(currentUser.require(principal), body == null ? null : body.theme());
        return ResponseEntity.noContent().build();
    }
}
