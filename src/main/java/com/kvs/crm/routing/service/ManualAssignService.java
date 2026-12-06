package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * A manager gives an open lead to a rep. The reason is optional and, when given, kept in the assignment history, with the manager as
 * the one who made the change. This bypasses the engine, as 04-routing-engine.md describes.
 */
@Service
public class ManualAssignService {

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    private final ApplicationEventPublisher events;

    public ManualAssignService(JdbcTemplate jdbc, LeadAccess access, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
    }

    @Transactional
    public void reassign(UserRef caller, UUID dealId, UUID toUser, String note, Instant now) {
        access.requireManager(caller);
        String reason = note == null || note.isBlank() ? null : note.trim();
        String status = jdbc.query("SELECT status FROM deals WHERE id = ?", rs -> rs.next() ? rs.getString(1) : null, dealId);
        if (status == null) {
            throw ApiException.notFound();
        }
        if (!"open".equals(status)) {
            throw ApiException.conflict("lead_closed", "Only open leads can be assigned");
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        // common.users holds every tenant's users: a lead may go only to this tenant's rep or manager
        Boolean isAssignable = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM common.users WHERE id = ? AND tenant_id = ? AND role IN ('REP', 'MANAGER') AND active)",
                Boolean.class, toUser, tenant);
        if (!Boolean.TRUE.equals(isAssignable)) {
            throw ApiException.badRequest("not_a_rep", "The target is not an active rep or manager");
        }

        Timestamp at = Timestamp.from(now);
        UUID from = jdbc.queryForObject("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, dealId);
        jdbc.update("UPDATE deals SET assigned_to = ?, version = version + 1, updated_at = ? WHERE id = ?", toUser, at, dealId);
        jdbc.update("UPDATE conversations SET assigned_agent_id = ?, updated_at = ? "
                + "WHERE id = (SELECT conversation_id FROM deals WHERE id = ?)", toUser, at, dealId);
        jdbc.update("INSERT INTO lead_routing (deal_id, tenant_id, assigned_at, queued_at) VALUES (?, ?, ?, NULL) "
                + "ON CONFLICT (deal_id) DO UPDATE SET assigned_at = EXCLUDED.assigned_at, queued_at = NULL", dealId, tenant, at);
        jdbc.update("INSERT INTO assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, note, created_by, created_at) "
                + "VALUES (?, ?, ?, ?, 'MANUAL', ?, ?, ?)", tenant, dealId, from, toUser, reason, caller.id(), at);
        Map<String, Object> data = Map.of("dealId", dealId, "reason", reason == null ? "Assigned by a manager" : reason);
        events.publishEvent(LiveEvent.toOwnerAndManagers(tenant, toUser, "lead.reassigned", data));
        if (from != null && !from.equals(toUser)) {
            events.publishEvent(LiveEvent.toRep(tenant, from, "lead.reassigned", data));
        }
    }
}
