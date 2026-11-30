package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.UserDirectory;
import com.kvs.crm.routing.service.PresenceService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Clock;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/routing/me")
public class PresenceController {

    public record StatusRequest(String status) {
    }

    private final PresenceService presence;
    private final UserDirectory users;
    private final Clock clock;

    public PresenceController(PresenceService presence, UserDirectory users, Clock clock) {
        this.presence = presence;
        this.users = users;
        this.clock = clock;
    }

    @PutMapping("/status")
    public ResponseEntity<Object> setStatus(@RequestBody StatusRequest request, Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).body(Map.of("error", "unknown_user"));
        }
        try {
            presence.setStatus(caller.get().id(), request == null ? null : request.status(), clock.instant());
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    /** The browser's heartbeat: active = the rep used the app in the last few minutes. Missing body counts as active. */
    public record HeartbeatRequest(Boolean active) {
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Void> heartbeat(@RequestBody(required = false) HeartbeatRequest request, Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).build();
        }
        boolean active = request == null || request.active() == null || request.active();
        presence.heartbeat(caller.get().id(), active, clock.instant());
        return ResponseEntity.noContent().build();
    }
    @GetMapping
    public ResponseEntity<Object> me(Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty()) {
            return ResponseEntity.status(403).body(java.util.Map.of("error", "unknown_user"));
        }
        return ResponseEntity.ok(presence.me(caller.get().id(), clock.instant()));
    }
}
