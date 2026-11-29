package com.kvs.crm.analytic;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The Me page's own numbers: each rep sees only what happened to their leads */
@SpringBootTest
@ActiveProfiles("test")
class MyMetricsIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;

    @Autowired KpiService kpis;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        cleanLeads(jdbc);
    }

    @Test
    void countsOnlyTheRepsOwnLeadsRepliesMissesAndOutcomes() {
        UUID replied = newLead(jdbc, null, null);
        pastAssignment(jdbc, replied, RAVI, "NEW", NOW.minus(Duration.ofMinutes(30)));
        owns(jdbc, replied, RAVI);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET first_response_at = ? WHERE id = ?",
                Timestamp.from(NOW.minus(Duration.ofMinutes(26))), replied); // 4 minutes after it arrived

        UUID won = newLead(jdbc, null, null);
        pastAssignment(jdbc, won, RAVI, "NEW", NOW.minus(Duration.ofHours(2)));
        owns(jdbc, won, RAVI);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won', closed_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofHours(1))), won);

        UUID missed = newLead(jdbc, null, null);
        pastAssignment(jdbc, missed, RAVI, "NEW", NOW.minus(Duration.ofHours(3)));
        jdbc.update("INSERT INTO " + SCHEMA + ".assignment (tenant_id, deal_id, from_user_id, to_user_id, reason, created_at) "
                + "VALUES (?, ?, ?, ?, 'SLA_REROUTE', ?)", TENANT, missed, RAVI, MEENA, Timestamp.from(NOW.minus(Duration.ofMinutes(170))));
        owns(jdbc, missed, MEENA);

        var ravi = TenantContext.callAs(TENANT, () -> kpis.mine(new UserRef(RAVI, "REP"), NOW.minus(Duration.ofDays(1)), NOW));
        assertThat(ravi).containsEntry("leadsAssigned", 3L).containsEntry("slaMissed", 1L).containsEntry("converted", 1L);
        assertThat((Double) ravi.get("medianFirstReplyMin")).isEqualTo(4.0);

        var meena = TenantContext.callAs(TENANT, () -> kpis.mine(new UserRef(MEENA, "REP"), NOW.minus(Duration.ofDays(1)), NOW));
        assertThat(meena).containsEntry("leadsAssigned", 1L).containsEntry("slaMissed", 0L).containsEntry("converted", 0L);
    }
}
