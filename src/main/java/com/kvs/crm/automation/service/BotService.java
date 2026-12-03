package com.kvs.crm.automation.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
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
 * The qualifying bot for a new lead: asks for the language (buttons), then the product (list), then the doctor of that
 * product (list, skipped when there is one or none), then, when the tenant has 2 or more active branches, the branch
 * (list), and routes the lead. Numbers belong to the tenant, so the branch answer
 * moves the lead to that branch before it is routed (docs/plans/10-multiple-numbers.md, decision 5).
 * It routes early when the customer types free text or stays silent for two minutes. A send failure routes at once.
 * State lives in bot_session: ASK_LANGUAGE, ASK_PRODUCT, ASK_BRANCH, DONE.
 */
@Slf4j
@Service
public class BotService {

    public static final Duration ANSWER_WINDOW = Duration.ofMinutes(2);
    static final int MAX_PRODUCT_ROWS = 10;
    static final int MAX_BRANCH_ROWS = 10;
    static final int MAX_DOCTOR_ROWS = 10;
    static final String DOCTOR_QUESTION = "Which doctor would you like to see?";

    private record Session(UUID contactId, UUID dealId, UUID conversationId, String step) {
    }

    private final JdbcTemplate jdbc;
    private final ContactMessenger messenger;
    private final RoutingEngine routing;
    private final BotSettingsService settings;
    private final LeadBranch leadBranch;
    private final FlowEngine flows;
    private final FlowSettingsService flowSettings;

    public BotService(JdbcTemplate jdbc, ContactMessenger messenger, RoutingEngine routing, BotSettingsService settings,
                      LeadBranch leadBranch, FlowEngine flows, FlowSettingsService flowSettings) {
        this.flows = flows;
        this.flowSettings = flowSettings;
        this.leadBranch = leadBranch;
        this.jdbc = jdbc;
        this.messenger = messenger;
        this.routing = routing;
        this.settings = settings;
    }

    /**
     * Starts the bot for a new lead. Returns false when the first question could not be sent, and the caller should route
     * the lead at once.
     */
    public boolean start(UUID contactId, UUID dealId, UUID conversationId, Instant now) {
        if (flowSettings.useFlows()) {
            // Plan 16: the active new-lead flow ("Lead intake") asks instead of the fixed questions below
            return flows.startNewLead(contactId, dealId, conversationId, now);
        }
        BotSettingsService.Texts texts = settings.current();
        String body = texts.languageQuestion();
        String metaId;
        try {
            metaId = messenger.sendButtons(contactId, body, List.of(
                    button("lang:en", texts.labelEnglish()),
                    button("lang:hi", texts.labelHindi()),
                    button("lang:other", texts.labelOther())));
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
        if (flows.onCustomerReply(contactId, replyId, now)) {
            return; // the contact is in a flow (plan 16), whichever engine is switched on now
        }
        Session session = openSession(contactId).orElse(null);
        if (session == null) {
            return;
        }
        if ("ASK_LANGUAGE".equals(session.step()) && replyId != null && replyId.startsWith("lang:")) {
            String code = replyId.substring("lang:".length());
            String language = "other".equals(code) ? null : code;
            jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    language, Timestamp.from(now), contactId);
            if (askProduct(session, now) || askBranch(session, now)) {
                return;
            }
        } else if ("ASK_PRODUCT".equals(session.step()) && replyId != null && replyId.startsWith("prod:")) {
            jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?",
                    replyId.substring("prod:".length()), Timestamp.from(now), session.dealId());
            if (askDoctor(session, now) || askBranch(session, now)) {
                return;
            }
        } else if ("ASK_DOCTOR".equals(session.step()) && replyId != null && replyId.startsWith("doc:")) {
            // Only an active doctor of the product's speciality is accepted; anything else leaves the lead without one
            jdbc.update("UPDATE deals SET doctor_id = (SELECT d.id FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.id = CAST(? AS uuid) AND d.active AND d.speciality = x.product), updated_at = ? WHERE id = ?",
                    session.dealId(), replyId.substring("doc:".length()), Timestamp.from(now), session.dealId());
            if (askBranch(session, now)) {
                return;
            }
        } else if ("ASK_BRANCH".equals(session.step()) && replyId != null && replyId.startsWith("branch:")) {
            try {
                leadBranch.move(session.dealId(), UUID.fromString(replyId.substring("branch:".length())), now);
            } catch (IllegalArgumentException e) {
                log.warn("Bot got a branch reply it could not read: {}", replyId);
            }
        }
        // Anything else (free text, an unexpected button, or a failed send) routes with what we have
        finish(session, now);
    }

    /** Routes the leads whose bot or flow has been silent too long (ANSWER_WINDOW, or the flow's timeout). Returns how many. */
    public int expireStale(Instant now) {
        int flowRuns = flows.expireStale(now);
        List<Session> stale = jdbc.query(
                "SELECT b.contact_id, b.deal_id, d.conversation_id, b.step FROM bot_session b "
                        + "JOIN deals d ON d.id = b.deal_id WHERE b.step <> 'DONE' AND b.updated_at < ?",
                (rs, i) -> new Session(rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class),
                        rs.getObject("conversation_id", UUID.class), rs.getString("step")),
                Timestamp.from(now.minus(ANSWER_WINDOW)));
        for (Session session : stale) {
            finish(session, now);
        }
        return stale.size() + flowRuns;
    }

    private boolean askProduct(Session session, Instant now) {
        List<Map<String, String>> rows = jdbc.query(
                "SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY code LIMIT ?",
                (rs, i) -> button("prod:" + rs.getString("code"), truncate(rs.getString("label"), 24)),
                MAX_PRODUCT_ROWS);
        if (rows.isEmpty()) {
            return false;
        }
        String body = settings.current().productQuestion();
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

    /**
     * Asks which doctor, from the active doctors whose speciality is the lead's product. With exactly one such doctor the
     * lead is given that doctor without asking. False when it did not ask (none, or one, or a failed send).
     */
    private boolean askDoctor(Session session, Instant now) {
        List<Map<String, String>> rows = jdbc.query(
                "SELECT d.id, d.name FROM doctor d JOIN deals x ON x.id = ? "
                        + "WHERE d.active AND d.speciality = x.product ORDER BY d.name LIMIT ?",
                (rs, i) -> button("doc:" + rs.getString("id"), truncate(rs.getString("name"), 24)),
                session.dealId(), MAX_DOCTOR_ROWS);
        if (rows.isEmpty()) {
            return false;
        }
        if (rows.size() == 1) {
            jdbc.update("UPDATE deals SET doctor_id = CAST(? AS uuid), updated_at = ? WHERE id = ?",
                    rows.get(0).get("id").substring("doc:".length()), Timestamp.from(now), session.dealId());
            return false;
        }
        String body = DOCTOR_QUESTION;
        String metaId;
        try {
            metaId = messenger.sendList(session.contactId(), body, "Choose", rows);
        } catch (RuntimeException e) {
            log.warn("Bot could not send the doctor list, routing the lead now: {}", e.getMessage());
            return false;
        }
        messenger.recordBotMessage(session.conversationId(), "interactive", body, metaId, now);
        jdbc.update("UPDATE bot_session SET step = 'ASK_DOCTOR', updated_at = ? WHERE contact_id = ?",
                Timestamp.from(now), session.contactId());
        return true;
    }

    /** Asks "Which branch?" when the tenant has 2 or more active branches. False when it did not ask. */
    private boolean askBranch(Session session, Instant now) {
        List<Map<String, Object>> branches = leadBranch.activeBranches();
        if (branches.size() < 2) {
            return false;
        }
        List<Map<String, String>> rows = branches.stream().limit(MAX_BRANCH_ROWS)
                .map(b -> button("branch:" + b.get("id"), truncate(String.valueOf(b.get("name")), 24)))
                .toList();
        String body = settings.current().branchQuestion();
        String metaId;
        try {
            metaId = messenger.sendList(session.contactId(), body, "Choose", rows);
        } catch (RuntimeException e) {
            log.warn("Bot could not send the branch list, routing the lead now: {}", e.getMessage());
            return false;
        }
        messenger.recordBotMessage(session.conversationId(), "interactive", body, metaId, now);
        jdbc.update("UPDATE bot_session SET step = 'ASK_BRANCH', updated_at = ? WHERE contact_id = ?",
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
