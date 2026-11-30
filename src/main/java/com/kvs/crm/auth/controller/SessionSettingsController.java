package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.service.SessionSettingsService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/** How long a user may be idle before sign-out. Everyone signed in reads it; only an admin changes it. */
@RestController
@RequestMapping("/api/v1/auth/session")
public class SessionSettingsController {

    public record IdleBody(Integer idleMinutes) {
    }

    private final SessionSettingsService service;
    private final CurrentUser currentUser;

    public SessionSettingsController(SessionSettingsService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Map<String, Object> get() {
        return Map.of("idleMinutes", service.idleMinutes(),
                "min", SessionSettingsService.MIN_IDLE_MINUTES, "max", SessionSettingsService.MAX_IDLE_MINUTES);
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody IdleBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return Map.of("idleMinutes", service.save(caller, body == null ? null : body.idleMinutes()));
    }
}
