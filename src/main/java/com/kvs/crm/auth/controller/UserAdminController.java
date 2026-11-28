package com.kvs.crm.auth.controller;

import com.kvs.crm.auth.service.UserAdminService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

/** Creating reps, changing your own password, and a manager's reset. Passwords are never returned. */
@RestController
public class UserAdminController {

    public record CreateRepRequest(String name, String email, String phone, String password,
                                   Integer maxActiveLeads, Integer maxNewPerHour, String weight) {
    }

    public record PasswordChangeRequest(String currentPassword, String newPassword) {
    }

    public record PasswordResetRequest(String newPassword) {
    }

    private final UserAdminService users;
    private final CurrentUser currentUser;

    public UserAdminController(UserAdminService users, CurrentUser currentUser) {
        this.users = users;
        this.currentUser = currentUser;
    }

    @PostMapping("/api/v1/routing/reps")
    public ResponseEntity<Object> createRep(@RequestBody CreateRepRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        UUID id = users.createRep(caller, body.name(), body.email(), body.phone(), body.password(),
                body.maxActiveLeads() == null ? 30 : body.maxActiveLeads(),
                body.maxNewPerHour() == null ? 8 : body.maxNewPerHour(),
                body.weight());
        return ResponseEntity.status(201).body(Map.of("userId", id));
    }

    @PostMapping("/api/v1/auth/password")
    public ResponseEntity<Void> changeOwnPassword(@RequestBody PasswordChangeRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        users.changeOwnPassword(caller, body.currentPassword(), body.newPassword());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/routing/reps/{userId}/password")
    public ResponseEntity<Void> resetPassword(@PathVariable UUID userId, @RequestBody PasswordResetRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        users.resetPassword(caller, userId, body.newPassword());
        return ResponseEntity.noContent().build();
    }
}
