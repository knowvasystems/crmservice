package com.kvs.crm.notification.controller;

import com.kvs.crm.auth.service.UserDirectory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** In-app alerts for managers: queue waits and escalations. Unacknowledged ones are listed. */
@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    private final JdbcTemplate jdbc;
    private final UserDirectory users;
    private final Clock clock;

    public AlertController(JdbcTemplate jdbc, UserDirectory users, Clock clock) {
        this.jdbc = jdbc;
        this.users = users;
        this.clock = clock;
    }

    @GetMapping
    public ResponseEntity<Object> open(Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty() || !caller.get().isManager()) {
            return ResponseEntity.status(403).body(Map.of("error", "managers_only"));
        }
        List<Map<String, Object>> alerts = jdbc.queryForList(
                "SELECT id, type, deal_id, message, created_at FROM alert WHERE acked_at IS NULL ORDER BY created_at DESC LIMIT 100");
        return ResponseEntity.ok(alerts);
    }

    @PostMapping("/{id}/ack")
    public ResponseEntity<Object> acknowledge(@PathVariable UUID id, Principal principal) {
        var caller = users.byEmail(principal == null ? null : principal.getName());
        if (caller.isEmpty() || !caller.get().isManager()) {
            return ResponseEntity.status(403).body(Map.of("error", "managers_only"));
        }
        int updated = jdbc.update("UPDATE alert SET acked_by = ?, acked_at = ? WHERE id = ? AND acked_at IS NULL",
                caller.get().id(), Timestamp.from(clock.instant()), id);
        return updated == 0 ? ResponseEntity.notFound().build() : ResponseEntity.noContent().build();
    }
}
