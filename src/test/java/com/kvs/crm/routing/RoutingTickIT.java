package com.kvs.crm.routing;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.routing.service.PresenceService;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.routing.service.RoutingTick;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The routing tick, the queue drain and presence, against the real database. The tick is called directly, not on a timer. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class RoutingTickIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;

    @Autowired RoutingTick tick;
    @Autowired RoutingEngine engine;
    @Autowired PresenceService presence;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
    }

    private void tickAt(Instant now) {
        TenantContext.runAs(TENANT, () -> tick.tickTenant(now));
    }

    /** A lead owned by rep, with a first-reply deadline and a reroute count */
    private UUID ownedLead(UUID rep, Instant slaDue, int reroutes) {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, rep);
        pastAssignment(jdbc, lead, rep, "NEW", NOW.minus(Duration.ofMinutes(30)));
        jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, assigned_at, sla_due_at, reroute_count) "
                        + "VALUES (?, ?, ?, ?, ?)",
                lead, TENANT, Timestamp.from(NOW.minus(Duration.ofMinutes(30))), Timestamp.from(slaDue), reroutes);
        return lead;
    }

    private void setSla(UUID lead, Instant slaDue) {
        jdbc.update("UPDATE " + SCHEMA + ".lead_routing SET sla_due_at = ? WHERE deal_id = ?", Timestamp.from(slaDue), lead);
    }

    private UUID owner(UUID lead) {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead);
    }

    private int rerouteCount(UUID lead) {
        return jdbc.queryForObject("SELECT reroute_count FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Integer.class, lead);
    }

    @Test
    void case10_breachedLeadMovesToAnotherRepWithFreshDeadline() {
        UUID lead = ownedLead(RAVI, NOW.minus(Duration.ofMinutes(1)), 0);

        tickAt(NOW);

        assertThat(owner(lead)).isEqualTo(MEENA);
        assertThat(rerouteCount(lead)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, lead).toInstant())
                .isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        assertThat(jdbc.queryForObject("SELECT reason FROM " + SCHEMA + ".assignment WHERE deal_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, lead)).isEqualTo("SLA_REROUTE");
    }

    @Test
    void case11_secondBreachExcludesEarlierOwnersAndCountsTwo() {
        UUID lead = ownedLead(RAVI, NOW.minus(Duration.ofMinutes(1)), 0);
        tickAt(NOW);
        assertThat(owner(lead)).isEqualTo(MEENA);

        setSla(lead, NOW.minus(Duration.ofMinutes(1)));
        tickAt(NOW);

        assertThat(owner(lead)).isEqualTo(KIRAN);
        assertThat(rerouteCount(lead)).isEqualTo(2);
    }

    @Test
    void case12_thirdBreachEscalatesAndKeepsTheOwner() {
        UUID lead = ownedLead(RAVI, NOW.minus(Duration.ofMinutes(1)), 2);

        tickAt(NOW);

        assertThat(owner(lead)).isEqualTo(RAVI);
        assertThat(jdbc.queryForObject("SELECT escalated FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Boolean.class, lead)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, lead))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE type = 'ESCALATION' AND deal_id = ?",
                Integer.class, lead)).isEqualTo(1);
    }

    @Test
    void case16_answeredLeadIsNotRerouted() {
        UUID lead = ownedLead(RAVI, NOW.minus(Duration.ofMinutes(1)), 0);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET first_response_at = ? WHERE id = ?", Timestamp.from(NOW), lead);
        setSla(lead, NOW.minus(Duration.ofMinutes(1)));
        // The first reply clears the deadline, as LeadService.recordFirstResponse does through stopSla
        TenantContext.runAs(TENANT, () -> engine.stopSla(lead));

        tickAt(NOW.plus(Duration.ofMinutes(6)));

        assertThat(owner(lead)).isEqualTo(RAVI);
        assertThat(rerouteCount(lead)).isZero();
    }

    @Test
    void case13_queueDrainsOldestFirstUntilTheRepIsFull() {
        UUID first = newLead(jdbc, null, null);
        UUID second = newLead(jdbc, null, null);
        UUID third = newLead(jdbc, null, null);
        for (UUID lead : new UUID[]{first, second, third}) {
            jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)",
                    lead, TENANT, Timestamp.from(NOW.minus(Duration.ofMinutes(30)))); // all queued 30 minutes ago...
        }
        jdbc.update("UPDATE " + SCHEMA + ".lead_routing SET queued_at = ? WHERE deal_id = ?",
                Timestamp.from(NOW.minus(Duration.ofMinutes(50))), first);
        jdbc.update("UPDATE " + SCHEMA + ".lead_routing SET queued_at = ? WHERE deal_id = ?",
                Timestamp.from(NOW.minus(Duration.ofMinutes(40))), second);
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");
        setRep(jdbc, KIRAN, "OFFLINE", 2, "1.00"); // room for two leads

        TenantContext.runAs(TENANT, () -> presence.setStatus(KIRAN, "ONLINE", NOW));

        assertThat(owner(first)).isEqualTo(KIRAN);
        assertThat(owner(second)).isEqualTo(KIRAN);
        assertThat(owner(third)).isNull();
    }

    @Test
    void queueWaitAlertIsRaisedOnceAfterTenMinutes() {
        UUID lead = newLead(jdbc, null, null);
        jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, queued_at) VALUES (?, ?, ?)",
                lead, TENANT, Timestamp.from(NOW.minus(Duration.ofMinutes(11))));
        setAllReps(jdbc, "OFFLINE", 30, 8, "1.00");

        tickAt(NOW);
        tickAt(NOW.plus(Duration.ofMinutes(1)));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE type = 'QUEUE_WAIT' AND deal_id = ?",
                Integer.class, lead)).isEqualTo(1);
    }

    @Test
    void repWithoutHeartbeatForTenMinutesGoesOffline() {
        setRep(jdbc, KIRAN, "ONLINE", 30, "1.00");
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET last_seen_at = ? WHERE user_id = ?",
                Timestamp.from(NOW.minus(Duration.ofMinutes(11))), KIRAN);
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET last_seen_at = ? WHERE user_id = ?",
                Timestamp.from(NOW.minus(Duration.ofMinutes(5))), MEENA);
        setRep(jdbc, MEENA, "ONLINE", 30, "1.00");

        tickAt(NOW);

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", String.class, KIRAN))
                .isEqualTo("OFFLINE");
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", String.class, MEENA))
                .isEqualTo("ONLINE");
    }

    @Test
    void presenceRefusesUnknownStatusesAndHeartbeatsKeepARepOnline() {
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> {
            presence.setStatus(KIRAN, "AWAY", NOW);
            return null;
        })).isInstanceOf(IllegalArgumentException.class);

        TenantContext.runAs(TENANT, () -> presence.heartbeat(KIRAN, true, NOW));
        assertThat(jdbc.queryForObject("SELECT last_seen_at FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", Timestamp.class, KIRAN).toInstant())
                .isEqualTo(NOW);
    }

    @Test
    void activityBringsAnOfflineRepOnlineAndInactivityDoesNot() {
        TenantContext.runAs(TENANT, () -> presence.setStatus(KIRAN, "OFFLINE", NOW));
        TenantContext.runAs(TENANT, () -> presence.heartbeat(KIRAN, false, NOW));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", String.class, KIRAN))
                .isEqualTo("OFFLINE");

        TenantContext.runAs(TENANT, () -> presence.heartbeat(KIRAN, true, NOW));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".rep_profile WHERE user_id = ?", String.class, KIRAN))
                .isEqualTo("ONLINE");
    }
}
