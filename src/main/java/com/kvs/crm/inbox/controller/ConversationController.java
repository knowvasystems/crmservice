package com.kvs.crm.inbox.controller;

import com.kvs.crm.inbox.service.OutboundMessageService;
import com.kvs.crm.inbox.service.OutboundMessageService.Caller;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/inbox/conversations")
public class ConversationController {

    private static final Logger log = LoggerFactory.getLogger(ConversationController.class);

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
        return send(principal, caller -> outbound.sendText(id, caller, request.text()));
    }

    public record SendTemplateRequest(UUID templateId) {
    }

    /** The approved templates for this conversation, with the exact text the customer would read */
    @GetMapping("/{id}/templates")
    public ResponseEntity<Object> templates(@PathVariable UUID id, Principal principal) {
        Caller caller = caller(principal);
        if (caller == null) {
            return ResponseEntity.status(403).body(Map.of("error", "unknown_user"));
        }
        try {
            return ResponseEntity.ok(outbound.templates(id, caller));
        } catch (OutboundMessageService.ConversationNotFoundException e) {
            return ResponseEntity.status(404).body(Map.of("error", "conversation_not_found"));
        } catch (OutboundMessageService.NotAssignedException e) {
            return ResponseEntity.status(403).body(Map.of("error", "not_assigned_to_you"));
        }
    }

    /** Sends one approved template by its id. Allowed outside the 24-hour window. */
    @PostMapping("/{id}/templates")
    public ResponseEntity<Object> sendTemplate(@PathVariable UUID id, @RequestBody SendTemplateRequest request, Principal principal) {
        if (request == null || request.templateId() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "template_required"));
        }
        return send(principal, caller -> outbound.sendTemplate(id, caller, request.templateId()));
    }

    private ResponseEntity<Object> send(Principal principal, java.util.function.Function<Caller, UUID> action) {
        Caller caller = caller(principal);
        if (caller == null) {
            return ResponseEntity.status(403).body(Map.of("error", "unknown_user"));
        }
        try {
            UUID messageId = action.apply(caller);
            return ResponseEntity.status(201).body(Map.of("messageId", messageId));
        } catch (OutboundMessageService.UnknownTemplateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown_template", "message", "That template is not approved."));
        } catch (OutboundMessageService.ConversationNotFoundException e) {
            return ResponseEntity.status(404).body(Map.of("error", "conversation_not_found"));
        } catch (OutboundMessageService.NotAssignedException e) {
            return ResponseEntity.status(403).body(Map.of("error", "not_assigned_to_you"));
        } catch (OutboundMessageService.OutsideWindowException e) {
            return ResponseEntity.status(409).body(Map.of("error", "outside_24h_window", "use", "template"));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
        } catch (RestClientResponseException e) {
            // Meta refused the send. Keep its code and message (they name no customer) so the rep sees why.
            MetaRefusal refusal = MetaRefusal.from(e.getResponseBodyAsString());
            log.warn("WhatsApp send refused by Meta: http={} code={} message={}", e.getStatusCode().value(), refusal.code(), refusal.message());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "whatsapp_send_failed");
            body.put("message", refusal.explain());
            if (refusal.code() != null) {
                body.put("metaCode", refusal.code());
            }
            return ResponseEntity.status(502).body(body);
        } catch (RestClientException e) {
            log.warn("WhatsApp send failed: {}", e.getClass().getSimpleName());
            return ResponseEntity.status(502).body(Map.of("error", "whatsapp_send_failed",
                    "message", "WhatsApp could not be reached. Try again."));
        }
    }

    /** Meta's error: {"error": {"code", "message", "error_data": {"details"}}} */
    record MetaRefusal(Integer code, String message) {
        private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

        static MetaRefusal from(String body) {
            try {
                var error = JSON.readTree(body == null ? "" : body).path("error");
                Integer code = error.path("code").isInt() ? error.path("code").asInt() : null;
                String details = error.path("error_data").path("details").asText("");
                String message = !details.isBlank() ? details : error.path("message").asText("");
                return new MetaRefusal(code, message.isBlank() ? null : message);
            } catch (Exception e) {
                return new MetaRefusal(null, null);
            }
        }

        /** What the rep sees under "Not delivered" */
        String explain() {
            if (code != null && code == 131030) {
                return "This is a Meta test number: it can only send to the numbers added under API Setup in Meta. Add this customer's number there.";
            }
            if (code != null && code == 190) {
                return "The number's access token has expired. An admin must paste a new one in Settings, WhatsApp.";
            }
            if (message != null) {
                return "WhatsApp refused it: " + message + (code == null ? "" : " (code " + code + ")");
            }
            return "WhatsApp refused it." + (code == null ? "" : " Code " + code + ".");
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
