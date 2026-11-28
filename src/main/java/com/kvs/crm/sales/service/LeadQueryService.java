package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The lead list ("My leads", "Queue", "All") and one lead's detail, with the 24-hour window and SLA countdown */
@Service
public class LeadQueryService {

    static final Duration SERVICE_WINDOW = Duration.ofHours(24);
    static final int MAX_PAGE_SIZE = 100;

    private static final String ROW_SQL =
            "SELECT d.id, d.title, d.status, d.channel, d.product, d.assigned_to, d.value, d.notes, d.next_follow_up_at, "
                    + "d.lost_reason, d.first_response_at, d.version, d.conversation_id, s.code AS stage, "
                    + "c.id AS contact_id, c.name AS contact_name, c.phone AS contact_phone, c.language AS contact_language, "
                    + "cv.last_message_text, cv.last_message_at, cv.last_inbound_at, lr.sla_due_at, lr.queued_at "
                    + "FROM deals d "
                    + "JOIN pipeline_stages s ON s.id = d.stage_id "
                    + "JOIN contacts c ON c.id = d.contact_id "
                    + "LEFT JOIN conversations cv ON cv.id = d.conversation_id "
                    + "LEFT JOIN lead_routing lr ON lr.deal_id = d.id ";

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public LeadQueryService(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public record Page(List<Map<String, Object>> items, int page, int size) {
    }

    /**
     * scope: mine (the caller's own), queue (no owner) or all. Queue and all are for managers only.
     * Only open leads are listed.
     */
    public Page list(UserRef caller, String scope, String stage, String q, int page, int size, Instant now) {
        String effectiveScope = scope == null || scope.isBlank() ? "mine" : scope;
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE d.status = 'open'");
        switch (effectiveScope) {
            case "mine" -> {
                where.append(" AND d.assigned_to = ?");
                args.add(caller.id());
            }
            case "queue" -> {
                requireManagerScope(caller);
                where.append(" AND d.assigned_to IS NULL");
            }
            case "all" -> requireManagerScope(caller);
            default -> throw ApiException.badRequest("bad_scope", "scope must be mine, queue or all");
        }
        if (stage != null && !stage.isBlank()) {
            where.append(" AND s.code = ?");
            args.add(stage);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (c.name ILIKE ? OR c.phone LIKE ?)");
            args.add("%" + q + "%");
            args.add("%" + q + "%");
        }
        int safeSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int safePage = Math.max(0, page);
        args.add(safeSize);
        args.add((long) safePage * safeSize);

        List<Map<String, Object>> rows = jdbc.query(
                ROW_SQL + where + " ORDER BY lr.sla_due_at NULLS LAST, cv.last_message_at DESC NULLS LAST LIMIT ? OFFSET ?",
                (rs, i) -> row(rs, now), args.toArray());
        return new Page(rows, safePage, safeSize);
    }

    /** One lead, with its assignment history. A rep who does not own it gets not found. */
    public Map<String, Object> detail(UserRef caller, UUID dealId, Instant now) {
        access.requireView(caller, dealId);
        List<Map<String, Object>> rows = jdbc.query(ROW_SQL + " WHERE d.id = ?", (rs, i) -> row(rs, now), dealId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        Map<String, Object> lead = new LinkedHashMap<>(rows.get(0));
        lead.put("history", jdbc.queryForList(
                "SELECT reason, note, from_user_id, to_user_id, created_by, created_at FROM assignment "
                        + "WHERE deal_id = ? ORDER BY created_at", dealId));
        return lead;
    }

    private void requireManagerScope(UserRef caller) {
        if (!caller.isManager()) {
            throw ApiException.forbidden("managers_only", "Only a manager can list all or queued leads");
        }
    }

    private static Map<String, Object> row(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getObject("id", UUID.class));
        m.put("title", rs.getString("title"));
        m.put("stage", rs.getString("stage"));
        m.put("status", rs.getString("status"));
        m.put("channel", rs.getString("channel"));
        m.put("product", rs.getString("product"));
        m.put("value", rs.getBigDecimal("value"));
        m.put("notes", rs.getString("notes"));
        m.put("assignedTo", rs.getObject("assigned_to", UUID.class));
        m.put("lostReason", rs.getString("lost_reason"));
        m.put("nextFollowUpAt", instant(rs.getTimestamp("next_follow_up_at")));
        m.put("firstResponseAt", instant(rs.getTimestamp("first_response_at")));
        m.put("version", rs.getInt("version"));
        m.put("conversationId", rs.getObject("conversation_id", UUID.class));
        Map<String, Object> contact = new LinkedHashMap<>();
        contact.put("id", rs.getObject("contact_id", UUID.class));
        contact.put("name", rs.getString("contact_name"));
        contact.put("phone", rs.getString("contact_phone"));
        contact.put("language", rs.getString("contact_language"));
        m.put("contact", contact);
        m.put("lastMessageText", rs.getString("last_message_text"));
        m.put("lastMessageAt", instant(rs.getTimestamp("last_message_at")));

        Instant lastInbound = instant(rs.getTimestamp("last_inbound_at"));
        m.put("windowOpen", lastInbound != null && now.isBefore(lastInbound.plus(SERVICE_WINDOW)));

        Instant sla = instant(rs.getTimestamp("sla_due_at"));
        m.put("slaDueAt", sla);
        m.put("slaSecondsLeft", sla == null ? null : Duration.between(now, sla).getSeconds());
        m.put("queued", rs.getTimestamp("queued_at") != null);
        return m;
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
