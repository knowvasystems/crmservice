package com.kvs.crm.automation.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.routing.service.RoutingEngine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The qualifying bot for a new lead: asks for the language (buttons), then the product (list), then routes the lead.
 * It routes early when the customer types free text or stays silent for two minutes. A send failure routes at once.
 * State lives in bot_session: ASK_LANGUAGE, ASK_PRODUCT, DONE.
 */
@Slf4j
@Service
public class BotService {

    public static final Duration ANSWER_WINDOW = Duration.ofMinutes(2);
    static final int MAX_PRODUCT_ROWS = 10;

    private record Session(UUID contactId, UUID dealId, UUID conversationId, String step) {
    }

    private final JdbcTemplate jdbc;
    private final ContactMessenger messenger;
    private final RoutingEngine routing;

    public BotService(JdbcTemplate jdbc, ContactMessenger messenger, RoutingEngine routing) {
        this.jdbc = jdbc;
        this.messenger = messenger;
        this.routing = routing;
    }

    /**
     * Starts the bot for a new lead. Returns false when the first question could not be sent, and the caller should route
     * the lead at once.
     */
    public boolean start(UUID contactId, UUID dealId, UUID conversationId, Instant now) {
        String body = "Hi! Which language would you like us to use?";
        String metaId;
        try {
            metaId = messenger.sendButtons(contactId, body, List.of(
                    button("lang:en", "English"),
                    button("lang:hi", "Hindi"),
                    button("lang:other", "Other")));
        } catch (RuntimeException e) {
            log.warn("Bot could not send the language question, routing the lead now: {}", e.getMessage());
            return false;
        }
        messenger.recordBotMessage(conversationId, "interactive", body, metaId, now);
        Timestamp at = Timestamp.from(now);
        jdbc.update("INSERT INTO bot_session (contact_id, tenant_id, deal_id, step, answers, started_at, updated_at) "
                + "VALUES (?, ?, ?, 'ASK_LANGUAGE', '{}'::jsonb, ?, ?) "
                + "ON CONFLICT (contact_id) DO UPDATE SET deal_id = EXCLUDED.deal_id, tenant_id = EXCLUDED.tenant_id, "
                + "step = 'ASK_LANGUAGE', answers = '{}'::jsonb, started_at = EXCLUDED.started_at, updated_at = EXCLUDED.updated_at",
                contactId, tenant(), dealId, at, at);
        return true;
    }

    /** A customer reply during an open bot session. replyId is the button or list row they picked, or null for free text. */
    public void onCustomerReply(UUID contactId, String replyId, Instant now) {
        Session session = openSession(contactId).orElse(null);
        if (session == null) {
            return;
        }
        if ("ASK_LANGUAGE".equals(session.step()) && replyId != null && replyId.startsWith("lang:")) {
            String code = replyId.substring("lang:".length());
            String language = "other".equals(code) ? null : code;
            jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    language, Timestamp.from(now), contactId);
            if (askProduct(session, now)) {
                return;
            }
        } else if ("ASK_PRODUCT".equals(session.step()) && replyId != null && replyId.startsWith("prod:")) {
            jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?",
                    replyId.substring("prod:".length()), Timestamp.from(now), session.dealId());
        }
        // Anything else (free text, an unexpected button, or a failed send) routes with what we have
        finish(session, now);
    }

    /** Routes the leads whose bot has been silent for ANSWER_WINDOW. Returns how many were routed. */
    public int expireStale(Instant now) {
        List<Session> stale = jdbc.query(
                "SELECT b.contact_id, b.deal_id, d.conversation_id, b.step FROM bot_session b "
                        + "JOIN deals d ON d.id = b.deal_id WHERE b.step <> 'DONE' AND b.updated_at < ?",
                (rs, i) -> new Session(rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class),
                        rs.getObject("conversation_id", UUID.class), rs.getString("step")),
                Timestamp.from(now.minus(ANSWER_WINDOW)));
        for (Session session : stale) {
            finish(session, now);
        }
        return stale.size();
    }

    private boolean askProduct(Session session, Instant now) {
        List<Map<String, String>> rows = jdbc.query(
                "SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY code LIMIT ?",
                (rs, i) -> button("prod:" + rs.getString("code"), truncate(rs.getString("label"), 24)),
                MAX_PRODUCT_ROWS);
        if (rows.isEmpty()) {
            return false;
        }
        String body = "Which product are you interested in?";
        String metaId;
        try {
            metaId = messenger.sendList(session.contactId(), body, "Choose", rows);
        } catch (RuntimeException e) {
            log.warn("Bot could not send the product list, routing the lead now: {}", e.getMessage());
            return false;
        }
        messenger.recordBotMessage(session.conversationId(), "interactive", body, metaId, now);
        jdbc.update("UPDATE bot_session SET step = 'ASK_PRODUCT', updated_at = ? WHERE contact_id = ?",
                Timestamp.from(now), session.contactId());
        return true;
    }

    /** Marks the session done and routes the lead, unless the lead was closed or already has an owner */
    private void finish(Session session, Instant now) {
        jdbc.update("UPDATE bot_session SET step = 'DONE', updated_at = ? WHERE contact_id = ?",
                Timestamp.from(now), session.contactId());
        Boolean unowned = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deals WHERE id = ? AND status = 'open' AND assigned_to IS NULL)",
                Boolean.class, session.dealId());
        if (Boolean.TRUE.equals(unowned)) {
            routing.route(session.dealId(), Set.of(), "NEW", now);
        }
    }

    private java.util.Optional<Session> openSession(UUID contactId) {
        return jdbc.query(
                        "SELECT b.contact_id, b.deal_id, d.conversation_id, b.step FROM bot_session b "
                                + "JOIN deals d ON d.id = b.deal_id WHERE b.contact_id = ? AND b.step <> 'DONE'",
                        (rs, i) -> new Session(rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class),
                                rs.getObject("conversation_id", UUID.class), rs.getString("step")),
                        contactId)
                .stream().findFirst();
    }

    private static Map<String, String> button(String id, String title) {
        return Map.of("id", id, "title", title);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
