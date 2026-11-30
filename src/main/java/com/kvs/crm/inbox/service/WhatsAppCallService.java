package com.kvs.crm.inbox.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.contact.entity.Contact;
import com.kvs.crm.contact.service.ContactService;
import com.kvs.crm.inbox.entity.Conversation;
import com.kvs.crm.notification.service.LiveEvent;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import com.kvs.crm.sales.service.LeadService;
import com.kvs.crm.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * WhatsApp voice calls (docs/plans/11-whatsapp-calling.md, Phase 1: the customer calls in).
 * The browser carries the audio straight to Meta over WebRTC; this service passes the SDP offer and answer between Meta's
 * "calls" webhook and the browser, decides who rings, lets exactly one person answer, and records the call.
 */
@Slf4j
@Service
public class WhatsAppCallService {

    /** A missed call asks for a callback within this time, as an Exotel missed call does */
    static final Duration CALLBACK_WITHIN = Duration.ofMinutes(15);

    private final JdbcTemplate jdbc;
    private final ContactService contacts;
    private final ConversationService conversations;
    private final LeadService leads;
    private final LeadBranch leadBranch;
    private final RoutingEngine routing;
    private final MetaGraph meta;
    private final ChannelSettings settings;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public WhatsAppCallService(JdbcTemplate jdbc, ContactService contacts, ConversationService conversations, LeadService leads,
                               LeadBranch leadBranch, RoutingEngine routing, MetaGraph meta, ChannelSettings settings,
                               ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.contacts = contacts;
        this.conversations = conversations;
        this.leads = leads;
        this.leadBranch = leadBranch;
        this.routing = routing;
        this.meta = meta;
        this.settings = settings;
        this.events = events;
        this.clock = clock;
    }

    private record Call(String id, UUID dealId, UUID conversationId, UUID contactId, String phoneNumberId, String status,
                        UUID answeredBy, Instant answeredAt) {
    }

    // ===== Meta's webhook =====

    /**
     * One entry of value.calls[]. Safe to apply twice: the webhook controller applies a "connect" at once (the customer
     * hangs up after about a minute) and the inbound job applies the stored event again later.
     */
    @Transactional
    public void onWebhook(JsonNode call, JsonNode value, String phoneNumberId) {
        String id = text(call, "id");
        String event = text(call, "event");
        if (id == null || event == null) {
            return;
        }
        if ("BUSINESS_INITIATED".equals(text(call, "direction"))) {
            return; // calls we make are Phase 2
        }
        if ("connect".equals(event)) {
            connect(id, call, value, phoneNumberId);
        } else if ("terminate".equals(event)) {
            terminate(id, call);
        }
    }

    private void connect(String id, JsonNode call, JsonNode value, String phoneNumberId) {
        String from = text(call, "from");
        String fromUserId = text(call, "from_user_id");
        String sdp = call.path("session").path("sdp").asText(null);
        if ((from == null && fromUserId == null) || sdp == null || phoneNumberId == null) {
            log.warn("Skipping a WhatsApp call connect without a caller, an SDP offer or a number");
            return;
        }
        // The same lock as an inbound message from this customer, so a call and a message don't open two leads
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, tenant() + ":" + (from != null ? from : fromUserId));
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_call WHERE id = ?)", Boolean.class, id))) {
            return; // already applied
        }
        Contact contact = contacts.findOrCreate(from, fromUserId, profileName(value, from));
        UUID branch = leadBranch.forContact(contact.getId());
        Conversation conversation = conversations.findOrCreate(contact.getId(), branch);
        Instant now = clock.instant();
        jdbc.update("UPDATE conversations SET phone_number_id = ?, updated_at = ? WHERE id = ?",
                phoneNumberId, Timestamp.from(now), conversation.getId());
        // A new lead is not routed yet: whoever answers takes it, and an unanswered call routes it (see missed)
        UUID dealId = leads.open(contact, conversation.getId(), branch, "WHATSAPP", phoneNumberId, null).deal().getId();
        jdbc.update("INSERT INTO whatsapp_call (id, tenant_id, deal_id, conversation_id, contact_id, phone_number_id, direction, status, offer_sdp, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'USER_INITIATED', 'RINGING', ?, ?)",
                id, tenant(), dealId, conversation.getId(), contact.getId(), phoneNumberId, sdp, Timestamp.from(now));

        Map<String, Object> data = new HashMap<>();
        data.put("callId", id);
        data.put("dealId", dealId);
        data.put("conversationId", conversation.getId());
        data.put("name", contact.getName());
        data.put("phone", contact.getPhone());
        data.put("sdp", sdp);
        ring(dealId, "call.incoming", data);
    }

    private void terminate(String id, JsonNode call) {
        Call c = find(id, false);
        if (c == null || "ENDED".equals(c.status()) || "MISSED".equals(c.status()) || "FAILED".equals(c.status())) {
            return; // unknown or already final
        }
        Instant now = clock.instant();
        Integer duration = call.path("duration").isNumber() ? call.path("duration").asInt() : null;
        String error = call.path("errors").path(0).path("message").asText(null);
        if ("ANSWERED".equals(c.status())) {
            int secs = duration != null ? duration : (int) Duration.between(c.answeredAt(), now).toSeconds();
            jdbc.update("UPDATE whatsapp_call SET status = 'ENDED', ended_at = ?, duration_sec = ?, error = ? WHERE id = ?",
                    Timestamp.from(now), secs, error, id);
        } else if ("DECLINED".equals(c.status())) {
            jdbc.update("UPDATE whatsapp_call SET ended_at = ? WHERE id = ?", Timestamp.from(now), id);
        } else {
            jdbc.update("UPDATE whatsapp_call SET status = 'MISSED', offer_sdp = NULL, ended_at = ?, error = ? WHERE id = ?",
                    Timestamp.from(now), error, id);
            missed(c, now);
        }
        ring(c.dealId(), "call.ended", Map.of("callId", id, "dealId", c.dealId()));
    }

    /** Nobody answered: route the lead if it has no owner, and give the owner a callback task, as for an Exotel missed call */
    private void missed(Call c, Instant now) {
        UUID owner = owner(c.dealId());
        if (owner == null && "open".equals(jdbc.queryForObject("SELECT status FROM deals WHERE id = ?", String.class, c.dealId()))) {
            routing.route(c.dealId(), Set.of(), "NEW", now);
            owner = owner(c.dealId());
        }
        jdbc.update("INSERT INTO task (tenant_id, deal_id, owner_id, type, due_at, created_at) VALUES (?, ?, ?, 'CALLBACK', ?, ?)",
                tenant(), c.dealId(), owner, Timestamp.from(now.plus(CALLBACK_WITHIN)), Timestamp.from(now));
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant(), owner, "call.missed", Map.of("dealId", c.dealId())));
    }

    // ===== The rep's browser =====

    /**
     * Answers a ringing call with the browser's SDP answer. The row lock makes the first person to answer the only one;
     * Meta is told while the lock is held, so a failed answer leaves the call ringing for the others.
     */
    @Transactional
    public Map<String, Object> answer(UserRef caller, String callId, String sdpAnswer) {
        if (sdpAnswer == null || sdpAnswer.isBlank()) {
            throw ApiException.badRequest("sdp_required", "The browser's call answer is missing");
        }
        Call c = find(callId, true);
        if (c == null) {
            throw ApiException.notFound();
        }
        if (!"RINGING".equals(c.status())) {
            throw ApiException.conflict("call_not_ringing", "ANSWERED".equals(c.status())
                    ? "Someone else answered this call." : "This call has ended.");
        }
        if (!mayAnswer(caller, c.dealId())) {
            throw ApiException.forbidden("not_your_call", "This call is for another branch.");
        }
        String token = token(c.phoneNumberId());
        try {
            meta.answerCall("pre_accept", token, c.phoneNumberId(), callId, "pre_accept", sdpAnswer);
            meta.answerCall("accept", token, c.phoneNumberId(), callId, "accept", sdpAnswer);
        } catch (MetaCallException e) {
            throw ApiException.badRequest("call_failed", "WhatsApp did not take the call: " + e.error().message());
        }
        Instant now = clock.instant();
        jdbc.update("UPDATE whatsapp_call SET status = 'ANSWERED', answered_by = ?, answered_at = ?, offer_sdp = NULL WHERE id = ?",
                caller.id(), Timestamp.from(now), callId);
        UUID owner = owner(c.dealId());
        if (owner == null) {
            takeLead(c.dealId(), caller.id(), now);
        }
        ring(c.dealId(), "call.taken", Map.of("callId", callId, "dealId", c.dealId(), "answeredBy", caller.id()));
        return Map.of("callId", callId, "dealId", c.dealId(), "conversationId", c.conversationId());
    }

    /** Hangs up a call this person answered. Meta is always told, even when the audio has already stopped. */
    @Transactional
    public void hangup(UserRef caller, String callId) {
        Call c = find(callId, true);
        if (c == null) {
            throw ApiException.notFound();
        }
        if (!"ANSWERED".equals(c.status())) {
            return; // already ended: nothing to do
        }
        if (!caller.id().equals(c.answeredBy()) && !caller.isManager()) {
            throw ApiException.forbidden("not_your_call", "Only the person on the call can hang it up.");
        }
        try {
            meta.endCall("terminate", token(c.phoneNumberId()), c.phoneNumberId(), callId, "terminate");
        } catch (MetaCallException e) {
            // The call is over for us either way; Meta's own terminate webhook ends it on its side
            log.warn("WhatsApp terminate failed for a call: {}", e.error().message());
        }
        Instant now = clock.instant();
        jdbc.update("UPDATE whatsapp_call SET status = 'ENDED', ended_at = ?, duration_sec = ? WHERE id = ?",
                Timestamp.from(now), (int) Duration.between(c.answeredAt(), now).toSeconds(), callId);
        ring(c.dealId(), "call.ended", Map.of("callId", callId, "dealId", c.dealId()));
    }

    /** The calls still ringing that this person may answer, for a browser that opens after the ring started */
    public List<Map<String, Object>> ringing(UserRef caller) {
        return jdbc.query("SELECT w.id, w.deal_id, w.conversation_id, w.offer_sdp, c.name, c.phone FROM whatsapp_call w "
                        + "JOIN contacts c ON c.id = w.contact_id WHERE w.status = 'RINGING' AND w.created_at > ? ORDER BY w.created_at",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("callId", rs.getString("id"));
                    m.put("dealId", rs.getObject("deal_id", UUID.class));
                    m.put("conversationId", rs.getObject("conversation_id", UUID.class));
                    m.put("sdp", rs.getString("offer_sdp"));
                    m.put("name", rs.getString("name"));
                    m.put("phone", rs.getString("phone"));
                    return m;
                }, Timestamp.from(clock.instant().minus(Duration.ofMinutes(2))))
                .stream().filter(m -> mayAnswer(caller, (UUID) m.get("dealId"))).toList();
    }

    // ===== Who rings =====

    /**
     * The people a call rings for: the lead's owner when online, else every online rep of the lead's branch; managers always.
     * The same people hear when it is taken or ends, so their ringing stops.
     */
    Set<UUID> ringFor(UUID dealId) {
        Set<UUID> reps = new LinkedHashSet<>();
        UUID owner = owner(dealId);
        if (owner != null && online(owner)) {
            reps.add(owner);
        } else {
            reps.addAll(jdbc.queryForList("SELECT u.id FROM common.users u JOIN rep_profile p ON p.user_id = u.id "
                    + "JOIN user_branch ub ON ub.user_id = u.id JOIN deals d ON d.branch_id = ub.branch_id "
                    + "WHERE d.id = ? AND u.role = 'REP' AND u.active AND p.status = 'ONLINE' ORDER BY u.id", UUID.class, dealId));
        }
        return reps;
    }

    private void ring(UUID dealId, String type, Map<String, Object> data) {
        String tenant = tenant();
        for (UUID rep : ringFor(dealId)) {
            events.publishEvent(LiveEvent.toRep(tenant, rep, type, data));
        }
        events.publishEvent(LiveEvent.toManagers(tenant, type, data));
    }

    private boolean mayAnswer(UserRef caller, UUID dealId) {
        if (caller.isManager()) {
            return true;
        }
        UUID owner = owner(dealId);
        if (caller.id().equals(owner)) {
            return true;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM user_branch ub JOIN deals d ON d.branch_id = ub.branch_id "
                + "WHERE d.id = ? AND ub.user_id = ?)", Boolean.class, dealId, caller.id()));
    }

    /** The person who answers an unowned lead's call takes the lead, as with an answered Exotel call */
    private void takeLead(UUID dealId, UUID to, Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?", to, at, dealId);
        jdbc.update("UPDATE conversations SET assigned_agent_id = ?, updated_at = ? WHERE id = (SELECT conversation_id FROM deals WHERE id = ?)",
                to, at, dealId);
        jdbc.update("UPDATE lead_routing SET assigned_at = ?, queued_at = NULL WHERE deal_id = ?", at, dealId);
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, note, created_at) "
                + "VALUES (?, ?, NULL, ?, 'CALL_ANSWERED', 'Answered the WhatsApp call', ?)", tenant(), dealId, to, at);
        events.publishEvent(LiveEvent.toRep(tenant(), to, "lead.assigned", Map.of("dealId", dealId)));
    }

    private Call find(String id, boolean lock) {
        List<Call> rows = jdbc.query("SELECT id, deal_id, conversation_id, contact_id, phone_number_id, status, answered_by, answered_at "
                        + "FROM whatsapp_call WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> new Call(rs.getString("id"), rs.getObject("deal_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                        rs.getObject("contact_id", UUID.class), rs.getString("phone_number_id"), rs.getString("status"),
                        rs.getObject("answered_by", UUID.class),
                        rs.getTimestamp("answered_at") == null ? null : rs.getTimestamp("answered_at").toInstant()),
                id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private UUID owner(UUID dealId) {
        List<UUID> rows = jdbc.queryForList("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, dealId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean online(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM rep_profile WHERE user_id = ? AND status = 'ONLINE')", Boolean.class, userId));
    }

    private String token(String phoneNumberId) {
        String token = settings.accessToken(phoneNumberId);
        if (token == null || token.isBlank()) {
            throw ApiException.conflict("number_not_connected", "This WhatsApp number has no saved access token. Connect it in Settings.");
        }
        return token;
    }

    private static String profileName(JsonNode value, String from) {
        for (JsonNode c : value.path("contacts")) {
            if (from == null || from.equals(c.path("wa_id").asText(null))) {
                String name = c.path("profile").path("name").asText(null);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
