package com.kvs.crm.sales;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.sales.service.LeadStageService.Patch;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The lead list, the lead detail, stage and close rules, manual reassignment, and the team board, on the real database */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class LeadApiIT {

    static final java.time.Instant NOW = TestClockConfig.MONDAY_11_IST;

    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");
    static final UserRef REP_MEENA = new UserRef(MEENA, "REP");
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired LeadQueryService queries;
    @Autowired LeadStageService stages;
    @Autowired ManualAssignService assigns;
    @Autowired TeamBoard team;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
    }

    private UUID leadOwnedBy(UUID rep) {
        UUID lead = newLead(jdbc, null, null);
        owns(jdbc, lead, rep);
        return lead;
    }

    private String stageOf(UUID lead) {
        return jdbc.queryForObject("SELECT s.code FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".pipeline_stages s ON s.id = d.stage_id "
                + "WHERE d.id = ?", String.class, lead);
    }

    private Patch stage(String code) {
        return new Patch(code, null, null, null, null, null, null, null);
    }

    @Test
    void repSeesOnlyTheirOwnLeadsAndManagerSeesAll() {
        UUID mine = leadOwnedBy(RAVI);
        leadOwnedBy(MEENA);

        var repList = TenantContext.callAs(TENANT, () -> queries.list(REP_RAVI, "mine", null, null, 0, 50, NOW));
        assertThat(repList.items()).hasSize(1);
        assertThat(repList.items().get(0).get("id")).isEqualTo(mine);

        var all = TenantContext.callAs(TENANT, () -> queries.list(MANAGER_USER, "all", null, null, 0, 50, NOW));
        assertThat(all.items()).hasSize(2);
    }

    @Test
    void repCannotListAllOrQueueAndCannotOpenAnotherReps_lead() {
        UUID meenas = leadOwnedBy(MEENA);

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> queries.list(REP_RAVI, "all", null, null, 0, 50, NOW)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> queries.detail(REP_RAVI, meenas, NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("not_found");
    }

    @Test
    void newLeadGoesThroughContactedQualifiedFollowUpAndBack() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> {
            stages.patch(REP_RAVI, lead, stage("CONTACTED"), NOW);
            stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW);
            stages.patch(REP_RAVI, lead, stage("FOLLOW_UP"), NOW);
            stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW);
        });
        assertThat(stageOf(lead)).isEqualTo("QUALIFIED");
    }

    @Test
    void skippingAStageIsRefused() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, stage("QUALIFIED"), NOW)))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("bad_transition");
    }

    @Test
    void losingNeedsAKnownReasonAndWonIsFinal() {
        UUID lead = leadOwnedBy(RAVI);
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", null, null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lost_reason_required");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", "BOGUS", null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("unknown_lost_reason");

        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, "won", null, null, null, null, null, null), NOW));
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("won");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, stage("CONTACTED"), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("lead_closed");
    }

    @Test
    void lostWithAReasonClosesTheLead() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead,
                new Patch(null, "lost", "PRICE", null, null, null, null, null), NOW));
        assertThat(jdbc.queryForObject("SELECT lost_reason FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("PRICE");
        assertThat(jdbc.queryForObject("SELECT closed_at IS NOT NULL FROM " + SCHEMA + ".deals WHERE id = ?", Boolean.class, lead)).isTrue();
    }

    @Test
    void onlyAManagerCanReopenAndItGoesToFollowUp() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, "lost", "OTHER", null, null, null, null, null), NOW));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, "open", null, null, null, null, null, null), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");

        TenantContext.runAs(TENANT, () -> stages.patch(MANAGER_USER, lead, new Patch(null, "open", null, null, null, null, null, null), NOW));
        assertThat(stageOf(lead)).isEqualTo("FOLLOW_UP");
        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".deals WHERE id = ?", String.class, lead)).isEqualTo("open");
    }

    @Test
    void staleVersionIsRefused() {
        UUID lead = leadOwnedBy(RAVI);
        TenantContext.runAs(TENANT, () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, "first", null), NOW));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT,
                () -> stages.patch(REP_RAVI, lead, new Patch(null, null, null, null, null, null, "second", 0), NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("version_conflict");
    }

    @Test
    void managerReassignLogsTheReasonAndTheHistoryShowsBothOwners() {
        UUID lead = leadOwnedBy(RAVI);

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(REP_RAVI, lead, MEENA, "try", NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> assigns.reassign(MANAGER_USER, lead, MEENA, "  ", NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("reason_required");

        TenantContext.runAs(TENANT, () -> assigns.reassign(MANAGER_USER, lead, MEENA, "Meena speaks Hindi", NOW));

        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, lead)).isEqualTo(MEENA);
        var history = TenantContext.callAs(TENANT, () -> queries.detail(MANAGER_USER, lead, NOW)).get("history");
        assertThat(history.toString()).contains("MANUAL").contains("Meena speaks Hindi");
    }

    @Test
    void teamBoardShowsEachRepWithLoadAndShift() {
        load(jdbc, RAVI, 3);
        var board = TenantContext.callAs(TENANT, () -> team.board(NOW));

        assertThat(board).hasSizeGreaterThanOrEqualTo(4);
        var ravi = board.stream().filter(r -> RAVI.equals(r.get("userId"))).findFirst().orElseThrow();
        assertThat(ravi.get("activeLeads")).isEqualTo(3L);
        assertThat(ravi.get("inShift")).isEqualTo(true);
    }
}
