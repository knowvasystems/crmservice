package com.kvs.crm.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.FlowService;
import com.kvs.crm.automation.service.FlowService.CreateBody;
import com.kvs.crm.automation.service.FlowService.FlowBody;
import com.kvs.crm.automation.service.FlowService.FlowDetail;
import com.kvs.crm.automation.service.FlowService.NodeBody;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The flows API (plan 16, "API"): drafts, saving with the validator, activation, copies, deletion */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowApiIT {

    static final UserRef ADMIN = new UserRef(UUID.fromString("a0000000-0000-4000-8000-000000000001"), "ADMIN");
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");

    @Autowired FlowService flows;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
    }

    private static <T> T asTenant(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    private FlowDetail leadIntake() {
        return asTenant(() -> flows.create(ADMIN, new CreateBody(null, "lead_intake", null, null)));
    }

    /** The flow as it is, with one step changed to point at a step that does not exist */
    private FlowBody broken(FlowDetail flow) {
        List<NodeBody> nodes = flow.nodes().stream()
                .map(n -> new NodeBody(n.key(), n.type(), n.config(), n.x(), n.y()))
                .toList();
        List<NodeBody> changed = new java.util.ArrayList<>(nodes);
        changed.replaceAll(n -> n.key().equals("ask_branch")
                ? new NodeBody("ask_branch", "send_list", json.createObjectNode().put("source", "branches").put("next", "nowhere"), 0, 0)
                : n);
        return new FlowBody(flow.name(), flow.description(), flow.triggerType(), flow.triggerConfig(), flow.branchId(),
                flow.entryNodeKey(), changed);
    }

    @Test
    void aLeadIntakeStarterIsAValidDraft() {
        FlowDetail flow = leadIntake();
        assertThat(flow.status()).isEqualTo("DRAFT");
        assertThat(flow.triggerType()).isEqualTo("NEW_LEAD");
        assertThat(flow.nodes()).extracting(n -> n.key()).contains("start", "ask_language", "ask_product", "ask_doctor", "ask_branch", "route");
        assertThat(flow.issues()).noneMatch(i -> "error".equals(i.severity()));
        assertThat(flow.canActivate()).isTrue();
    }

    @Test
    void aDraftSavesWithItsProblemsAndCannotBeActivated() {
        FlowDetail flow = leadIntake();
        FlowDetail saved = asTenant(() -> flows.save(ADMIN, flow.id(), broken(flow)));

        assertThat(saved.status()).isEqualTo("DRAFT");
        assertThat(saved.issues()).extracting(i -> i.code()).contains("missing_target");
        assertThat(saved.canActivate()).isFalse();
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_invalid"));
    }

    @Test
    void anActiveFlowIsLockedUntilItIsDeactivated() {
        FlowDetail flow = leadIntake();
        FlowDetail active = asTenant(() -> flows.activate(ADMIN, flow.id()));
        assertThat(active.status()).isEqualTo("ACTIVE");
        // The draft starts at version 1; each activation bumps it (plan 16)
        assertThat(active.version()).isEqualTo(2);

        assertThatThrownBy(() -> asTenant(() -> flows.save(ADMIN, flow.id(), broken(flow))))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("flow_active"));
        assertThatThrownBy(() -> asTenant(() -> flows.delete(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class);

        FlowDetail draft = asTenant(() -> flows.deactivate(ADMIN, flow.id()));
        assertThat(draft.status()).isEqualTo("DRAFT");
        assertThat(asTenant(() -> flows.activate(ADMIN, flow.id())).version()).isEqualTo(3);
    }

    @Test
    void onlyOneActiveLeadFlowAnswersNewLeads() {
        FlowDetail first = leadIntake();
        asTenant(() -> flows.activate(ADMIN, first.id()));

        FlowDetail second = leadIntake();
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, second.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("lead_flow_taken"));
        assertThat(asTenant(() -> flows.get(ADMIN, second.id())).status()).isEqualTo("DRAFT");
    }

    @Test
    void aDeletedDraftIsGone() {
        FlowDetail flow = leadIntake();
        assertThat(asTenant(() -> flows.delete(ADMIN, flow.id())).result()).isEqualTo("deleted");
        assertThatThrownBy(() -> asTenant(() -> flows.get(ADMIN, flow.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("not_found"));
    }

    @Test
    void aFlowWithRunsIsArchivedInsteadOfDeleted() {
        FlowDetail flow = leadIntake();
        UUID contact = contact(jdbc, "+919900000778", null);
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_run (tenant_id, flow_id, flow_version, contact_id, status) "
                + "VALUES (?, ?, 1, ?, 'COMPLETED')", TENANT, flow.id(), contact);
        assertThat(asTenant(() -> flows.delete(ADMIN, flow.id())).result()).isEqualTo("archived");
        assertThat(asTenant(() -> flows.get(ADMIN, flow.id())).status()).isEqualTo("ARCHIVED");
    }

    @Test
    void aCopyIsADraftWithTheSameSteps() {
        FlowDetail flow = leadIntake();
        FlowDetail copy = asTenant(() -> flows.duplicate(ADMIN, flow.id()));
        assertThat(copy.id()).isNotEqualTo(flow.id());
        assertThat(copy.status()).isEqualTo("DRAFT");
        assertThat(copy.name()).endsWith("(copy)");
        assertThat(copy.nodes()).hasSameSizeAs(flow.nodes());
    }

    @Test
    void managersCanReadButNotWrite() {
        FlowDetail flow = leadIntake();
        assertThat(asTenant(() -> flows.list(MANAGER_USER))).isNotEmpty();
        assertThat(asTenant(() -> flows.get(MANAGER_USER, flow.id())).id()).isEqualTo(flow.id());
        assertThatThrownBy(() -> asTenant(() -> flows.create(MANAGER_USER, new CreateBody("x", "blank", "MANUAL", null))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aManualFlowCanBeTurnedOnAndAKeywordFlowCannotYet() {
        FlowDetail manual = asTenant(() -> flows.create(ADMIN, new CreateBody("Product sale", "blank", "MANUAL", null)));
        NodeBody start = new NodeBody("start", "start", json.createObjectNode().put("next", "route"), 0, 0);
        NodeBody route = new NodeBody("route", "route", json.createObjectNode(), 0, 100);
        asTenant(() -> flows.save(ADMIN, manual.id(), new FlowBody(manual.name(), null, "MANUAL", json.createObjectNode(), null, "start",
                List.of(start, route))));
        assertThat(asTenant(() -> flows.activate(ADMIN, manual.id())).status()).isEqualTo("ACTIVE");

        FlowDetail keyword = asTenant(() -> flows.create(ADMIN, new CreateBody("Price words", "blank", "KEYWORD", null)));
        assertThatThrownBy(() -> asTenant(() -> flows.activate(ADMIN, keyword.id())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("trigger_not_supported"));
    }

    @Test
    void aStarterThatDoesNotExistYetIsRefused() {
        assertThatThrownBy(() -> asTenant(() -> flows.create(ADMIN, new CreateBody("Booking", "booking", "MANUAL", null))))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("starter_unavailable"));
    }
}
