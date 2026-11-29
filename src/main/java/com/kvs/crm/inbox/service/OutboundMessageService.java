package com.kvs.crm.inbox.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.List;
import java.util.UUID;

/**
 * A rep's reply to a customer. Free-form text is allowed only inside WhatsApp's 24-hour window after the customer's last
 * message. Outside it, the caller must use an approved template.
 */
@Service
public class OutboundMessageService {

    public static final Duration SERVICE_WINDOW = Duration.ofHours(24);

    /** The signed-in user, and their role from common.users */
    public record Caller(UUID id, String role) {
    }

    public static class ConversationNotFoundException extends RuntimeException {
    }

    public static class NotAssignedException extends RuntimeException {
    }

    public static class OutsideWindowException extends RuntimeException {
    }

    private record Row(UUID contactId, UUID assignedAgent, Instant lastInboundAt, String phone) {
    }

    private final JdbcTemplate jdbc;
    private final WhatsAppClient whatsapp;
    private final LeadService leads;
    private final RoutingEngine routing;
    private final TransactionTemplate tx;
    private final Clock clock;

    public OutboundMessageService(JdbcTemplate jdbc, WhatsAppClient whatsapp, LeadService leads, RoutingEngine routing,
                                  TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.whatsapp = whatsapp;
        this.leads = leads;
        this.routing = routing;
        this.tx = tx;
        this.clock = clock;
    }

    /** Sends text and returns the stored message's ID. The Meta call happens before the row is written. */
    public UUID sendText(UUID conversationId, Caller caller, String body) {
        Instant now = clock.instant();
        List<Row> rows = jdbc.query(
                "SELECT c.contact_id, c.assigned_agent_id, c.last_inbound_at, ct.phone "
                        + "FROM conversations c JOIN contacts ct ON ct.id = c.contact_id WHERE c.id = ?",
                (rs, i) -> new Row(
                        rs.getObject("contact_id", UUID.class),
                        rs.getObject("assigned_agent_id", UUID.class),
                        rs.getTimestamp("last_inbound_at") == null ? null : rs.getTimestamp("last_inbound_at").toInstant(),
                        rs.getString("phone")),
                conversationId);
        if (rows.isEmpty()) {
            throw new ConversationNotFoundException();
        }
        Row row = rows.get(0);

        boolean manager = "MANAGER".equals(caller.role()) || "ADMIN".equals(caller.role());
        if (!manager && !caller.id().equals(row.assignedAgent())) {
            throw new NotAssignedException();
        }
        if (row.lastInboundAt() == null || now.isAfter(row.lastInboundAt().plus(SERVICE_WINDOW))) {
            throw new OutsideWindowException();
        }

        String to = row.phone() == null ? "" : row.phone().replaceAll("[^0-9]", "");
        if (to.isEmpty()) {
            throw new IllegalStateException("The contact has no phone number");
        }
        String phoneNumberId = jdbc.queryForList(
                        "SELECT COALESCE(c.phone_number_id, (SELECT n.external_id FROM common.channel_number n "
                                + "WHERE n.provider = 'WHATSAPP' AND n.tenant_id = ? ORDER BY n.external_id LIMIT 1)) "
                                + "FROM conversations c WHERE c.id = ?",
                        String.class, tenant(), conversationId)
                .stream().filter(Objects::nonNull).findFirst()
                .orElseThrow(() -> new IllegalStateException("No WhatsApp number is set up for this tenant"));

        String metaMessageId = whatsapp.sendText(phoneNumberId, to, body);
        return tx.execute(status -> store(row.contactId(), conversationId, caller.id(), body, metaMessageId, now));
    }

    private UUID store(UUID contactId, UUID conversationId, UUID senderId, String body, String metaMessageId, Instant now) {
        Timestamp at = Timestamp.from(now);
        UUID messageId = jdbc.queryForObject(
                "INSERT INTO messages (tenant_id, conversation_id, sender_type, sender_id, content_type, content_text, message_id, status, created_at) "
                        + "VALUES (?, ?, 'agent', ?, 'text', ?, ?, 'sent', ?) RETURNING id",
                UUID.class, tenant(), conversationId, senderId, body, metaMessageId, at);
        jdbc.update("UPDATE conversations SET last_message_text = ?, last_message_at = ?, last_reply_at = ?, updated_at = ? WHERE id = ?",
                body, at, at, at, conversationId);
        leads.recordFirstResponse(contactId, now).ifPresent(routing::stopSla);
        return messageId;
    }
    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
