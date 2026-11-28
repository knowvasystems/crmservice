package com.kvs.crm.routing.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One pass of the routing tick for one tenant: re-route leads past their first-reply deadline, escalate the ones that keep
 * slipping, alert on long queue waits, drain the queue, and take reps who went silent offline.
 */
@Service
public class RoutingTick {

    public static final int MAX_REROUTES = 2;
    public static final Duration QUEUE_ALERT_AFTER = Duration.ofMinutes(10);
    public static final Duration PRESENCE_TIMEOUT = Duration.ofMinutes(10);

    private record Breach(UUID dealId, int rerouteCount, UUID owner) {
    }

    private final JdbcTemplate jdbc;
    private final RoutingEngine routing;
    private final QueueDrain drain;

    public RoutingTick(JdbcTemplate jdbc, RoutingEngine routing, QueueDrain drain) {
        this.jdbc = jdbc;
        this.routing = routing;
        this.drain = drain;
    }

    /** Runs in the current tenant's context */
    public void tickTenant(Instant now) {
        reroute(now);
        alertLongQueueWaits(now);
        drain.drain(now);
        sweepSilentReps(now);
    }

    private void reroute(Instant now) {
        List<Breach> breaches = jdbc.query(
                "SELECT r.deal_id, r.reroute_count, d.assigned_to FROM lead_routing r JOIN deals d ON d.id = r.deal_id "
                        + "WHERE r.sla_due_at IS NOT NULL AND r.sla_due_at <= ? AND r.escalated = false "
                        + "AND d.status = 'open' AND d.assigned_to IS NOT NULL",
                (rs, i) -> new Breach(rs.getObject("deal_id", UUID.class), rs.getInt("reroute_count"),
                        rs.getObject("assigned_to", UUID.class)),
                Timestamp.from(now));
        for (Breach b : breaches) {
            if (b.rerouteCount() >= MAX_REROUTES) {
                escalate(b.dealId(), now);
                continue;
            }
            jdbc.update("UPDATE lead_routing SET reroute_count = reroute_count + 1 WHERE deal_id = ?", b.dealId());
            Set<UUID> exclude = new HashSet<>(pastOwners(b.dealId()));
            exclude.add(b.owner());
            routing.route(b.dealId(), exclude, "SLA_REROUTE", now);
        }
    }

    /** Flags the lead, alerts a manager, and stops automatic re-routing. The owner stays. */
    private void escalate(UUID dealId, Instant now) {
        jdbc.update("UPDATE lead_routing SET escalated = true, sla_due_at = NULL WHERE deal_id = ?", dealId);
        alert("ESCALATION", dealId, "Lead not answered after " + MAX_REROUTES + " re-routes. A manager needs to act.", now);
    }

    private void alertLongQueueWaits(Instant now) {
        List<UUID> due = jdbc.queryForList(
                "SELECT deal_id FROM lead_routing WHERE queued_at IS NOT NULL AND queued_at <= ? AND queued_alert_sent = false",
                UUID.class, Timestamp.from(now.minus(QUEUE_ALERT_AFTER)));
        for (UUID dealId : due) {
            alert("QUEUE_WAIT", dealId, "Lead has waited in the queue for more than 10 minutes.", now);
            jdbc.update("UPDATE lead_routing SET queued_alert_sent = true WHERE deal_id = ?", dealId);
        }
    }

    /** Reps who are ONLINE but have sent no heartbeat for PRESENCE_TIMEOUT go OFFLINE */
    private void sweepSilentReps(Instant now) {
        jdbc.update("UPDATE rep_profile SET status = 'OFFLINE', status_changed_at = ? "
                        + "WHERE status = 'ONLINE' AND COALESCE(last_seen_at, status_changed_at) < ?",
                Timestamp.from(now), Timestamp.from(now.minus(PRESENCE_TIMEOUT)));
    }

    private List<UUID> pastOwners(UUID dealId) {
        return jdbc.queryForList("SELECT DISTINCT to_user_id FROM assignment WHERE deal_id = ? AND to_user_id IS NOT NULL",
                UUID.class, dealId);
    }

    private void alert(String type, UUID dealId, String message, Instant now) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) VALUES (?, ?, ?, ?, ?)",
                tenant, type, dealId, message, Timestamp.from(now));
    }
}
