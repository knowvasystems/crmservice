package com.kvs.crm.inbox.controller;

import com.kvs.crm.inbox.service.OutboundMessageService;
import com.kvs.crm.inbox.service.OutboundMessageService.Caller;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/inbox/conversations")
public class ConversationController {

    public record SendTextRequest(String text) {
    }

    private final OutboundMessageService outbound;
    private final JdbcTemplate jdbc;

    public ConversationController(OutboundMessageService outbound, JdbcTemplate jdbc) {
        this.outbound = outbound;
        this.jdbc = jdbc;
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<Object> sendText(@PathVariable UUID id, @RequestBody SendTextRequest request, Principal principal) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "text_required"));
        }
        Caller caller = caller(principal);
        if (caller == null) {
            return ResponseEntity.status(403).body(Map.of("error", "unknown_user"));
        }
        try {
            UUID messageId = outbound.sendText(id, caller, request.text());
            return ResponseEntity.status(201).body(Map.of("messageId", messageId));
        } catch (OutboundMessageService.ConversationNotFoundException e) {
            return ResponseEntity.status(404).body(Map.of("error", "conversation_not_found"));
        } catch (OutboundMessageService.NotAssignedException e) {
            return ResponseEntity.status(403).body(Map.of("error", "not_assigned_to_you"));
        } catch (OutboundMessageService.OutsideWindowException e) {
            return ResponseEntity.status(409).body(Map.of("error", "outside_24h_window", "use", "template"));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
        } catch (RestClientException e) {
            return ResponseEntity.status(502).body(Map.of("error", "whatsapp_send_failed"));
        }
    }

    /** The signed-in user, matched by email (the token's subject). Null when no active user has that email. */
    private Caller caller(Principal principal) {
        if (principal == null || principal.getName() == null) {
            return null;
        }
        List<Caller> rows = jdbc.query(
                "SELECT id, role FROM common.users WHERE lower(email) = lower(?) AND active",
                (rs, i) -> new Caller(rs.getObject("id", UUID.class), rs.getString("role")),
                principal.getName());
        return rows.isEmpty() ? null : rows.get(0);
    }
}
