package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.automation.service.FlowService;
import com.kvs.crm.automation.service.FlowService.CreateBody;
import com.kvs.crm.automation.service.FlowService.FlowDetail;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 of plan 16: the send_template, ask_call_permission and wait_call_permission steps, a flow started by a tap on a
 * template button (TEMPLATE_REPLY), a flow a rep starts from a lead, and the Booking and Call permission starters.
 * WhatsApp is mocked: nothing reaches a phone.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowPhase3IT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String WABA = "200000000000009";
    static final UserRef ADMIN = new UserRef(UUID.fromString("a0000000-0000-4000-8000-000000000001"), "ADMIN");

    @Autowired FlowEngine flows;
    @Autowired FlowService service;
    @Autowired JdbcTemplate jdbc;
    @MockBean WhatsAppClient whatsapp;

    private UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE meta_id LIKE 'phase3-%'");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES ('100000000000009', ?, 'unused-in-tests', true, (SELECT id FROM common.users WHERE email = 'admin@test'))", WABA);
        contact = contact(jdbc, "+919900000558", null);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Rao' WHERE id = ?", contact);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.T1", "wamid.T2", "wamid.T3", "wamid.T4");
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.P1", "wamid.P2");
        when(whatsapp.sendCallPermissionRequest(anyString(), anyString(), anyString())).thenReturn("wamid.C1", "wamid.C2");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.L1", "wamid.L2");
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template WHERE meta_id LIKE 'phase3-%'");
    }

    // ===== Helpers =====

    private UUID flow(String trigger, String triggerConfig, String policy) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, trigger_config, entry_node_key, fallback_policy) "
                + "VALUES (?, ?, 'ACTIVE', ?, CAST(? AS jsonb), 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT,
                "Phase 3 " + UUID.randomUUID(), trigger, triggerConfig, policy);
    }

    private UUID newLeadFlow() {
        return flow("NEW_LEAD", "{}", "{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":1,\"timeoutMinutes\":10,\"onExhaust\":\"ROUTE\"}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private void template(String name, String body, String variables, boolean callPermission) {
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, variables, status, enabled, call_permission) "
                + "VALUES (?, ?, ?, ?, 'en', 'UTILITY', ?, CAST(? AS jsonb), 'APPROVED', true, ?)",
                TENANT, WABA, "phase3-" + name, name, body, variables, callPermission);
    }

    /** start → ask_call → wait_call (Allow: thanks, Decline: no_call) → to_rep */
    private void callFlow() {
        UUID f = newLeadFlow();
        node(f, "start", "start", "{\"next\":\"ask_call\"}");
        node(f, "ask_call", "ask_call_permission", "{\"text\":\"May we call you?\",\"next\":\"wait_call\"}");
        node(f, "wait_call", "wait_call_permission", "{\"accept_next\":\"thanks\",\"reject_next\":\"no_call\"}");
        node(f, "thanks", "send_message", "{\"text\":\"We will call you soon\",\"next\":\"to_rep\"}");
        node(f, "no_call", "send_message", "{\"text\":\"We will keep writing here\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
    }

    private void start() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
    }

    private boolean reply(String replyId) {
        return TenantContext.callAs(TENANT, () -> flows.onCustomerReply(contact, replyId, null, NOW));
    }

    private <T> T asTenant(Supplier<T> work) {
        return TenantContext.callAs(TENANT, work::get);
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ? ORDER BY started_at DESC, id LIMIT 1", String.class, contact);
    }

    private UUID owner() {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    private int callbackTasks() {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".task WHERE deal_id = ? AND type = 'CALLBACK' AND done_at IS NULL",
                Integer.class, deal);
    }

    private void closeWindow() {
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_inbound_at = ? WHERE id = ?", Timestamp.from(NOW.minus(Duration.ofHours(30))), conversation);
    }

    // ===== send_template =====

    @Test
    void anApprovedTemplateIsSentWithTheLeadsValuesAndShownInTheThread() {
        template("phase3_hello", "Hello {{1}}, we have news for you.", "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"}]", false);
        UUID f = newLeadFlow();
        node(f, "start", "start", "{\"next\":\"tpl\"}");
        node(f, "tpl", "send_template", "{\"template\":\"phase3_hello\",\"language\":\"en\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
        start();

        verify(whatsapp).sendTemplate(eq("100000000000009"), anyString(), eq("phase3_hello"), eq("en"), eq(List.of("Asha")));
        assertThat(jdbc.queryForList("SELECT content_text || '|' || template_name FROM " + SCHEMA + ".messages WHERE conversation_id = ? AND content_type = 'template'",
                String.class, conversation)).containsExactly("Hello Asha, we have news for you.|phase3_hello");
        assertThat(status()).isEqualTo("ROUTED");
    }

    @Test
    void aTemplateThatIsNotApprovedRoutesTheLeadWithoutSending() {
        UUID f = newLeadFlow();
        node(f, "start", "start", "{\"next\":\"tpl\"}");
        node(f, "tpl", "send_template", "{\"template\":\"phase3_missing\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
        start();

        verify(whatsapp, never()).sendTemplate(anyString(), anyString(), anyString(), anyString(), anyList());
        assertThat(jdbc.queryForObject("SELECT end_reason FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("no_template");
        assertThat(owner()).isNotNull();
    }

    // ===== Call permission =====

    @Test
    void allowingCallsGivesTheLeadAnOwnerWithACallbackTaskAndFollowsTheAllowPath() {
        callFlow();
        start();
        verify(whatsapp).sendCallPermissionRequest(eq("100000000000009"), anyString(), eq("May we call you?"));
        assertThat(status()).isEqualTo("ACTIVE");
        assertThat(owner()).isNull();

        assertThat(reply("call_permission:accept")).isTrue();
        assertThat(owner()).isNotNull();
        assertThat(callbackTasks()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT owner_id FROM " + SCHEMA + ".task WHERE deal_id = ?", UUID.class, deal)).isEqualTo(owner());
        verify(whatsapp).sendText(anyString(), anyString(), eq("We will call you soon"));
        assertThat(status()).isEqualTo("ROUTED");
    }

    @Test
    void whenWhatsAppWontAskAgainTheLeadGoesToARepWithACallbackTask() {
        callFlow();
        when(whatsapp.sendCallPermissionRequest(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException(
                "400 Bad Request: {\"error\":{\"message\":\"(#138009) Limit reached for call permission request sends\"}}"));
        start();

        assertThat(jdbc.queryForObject("SELECT status || ':' || end_reason FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("ROUTED:call_permission_limit");
        assertThat(owner()).isNotNull();
        assertThat(callbackTasks()).isEqualTo(1);
        verify(whatsapp, never()).sendText(anyString(), anyString(), anyString());
    }

    @Test
    void anyOtherFailedCallRequestStillFailsTheRun() {
        callFlow();
        when(whatsapp.sendCallPermissionRequest(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("500 Server Error"));
        start();

        assertThat(status()).isEqualTo("FAILED");
        assertThat(callbackTasks()).isZero();
    }

    @Test
    void decliningCallsFollowsTheDeclinePathWithoutATask() {
        callFlow();
        start();
        reply("call_permission:reject");

        assertThat(callbackTasks()).isZero();
        verify(whatsapp).sendText(anyString(), anyString(), eq("We will keep writing here"));
        assertThat(status()).isEqualTo("ROUTED");
    }

    @Test
    void aTypedMessageWhileWaitingForTheAnswerIsAnUnknownReply() {
        callFlow();
        start();
        reply(null);              // asked again once (the wait step sends nothing)
        assertThat(status()).isEqualTo("ACTIVE");
        reply("something");
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(callbackTasks()).isZero();
    }

    @Test
    void outsideTheWindowWithoutACallPermissionTemplateTheLeadIsRouted() {
        callFlow();
        closeWindow();
        start();
        assertThat(jdbc.queryForObject("SELECT end_reason FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact))
                .isEqualTo("no_call_permission_template");
        verify(whatsapp, never()).sendCallPermissionRequest(anyString(), anyString(), anyString());
    }

    @Test
    void outsideTheWindowAnApprovedCallPermissionTemplateAsks() {
        callFlow();
        closeWindow();
        template("phase3_call", "May we call you about your enquiry?", "[]", true);
        start();
        verify(whatsapp, never()).sendCallPermissionRequest(anyString(), anyString(), anyString());
        verify(whatsapp).sendTemplate(anyString(), anyString(), eq("phase3_call"), eq("en"), eq(List.of()));
        assertThat(status()).isEqualTo("ACTIVE");
    }

    // ===== Template-reply trigger =====

    @Test
    void aTapOnATemplateButtonStartsTheFlowThatListsIt() {
        UUID f = flow("TEMPLATE_REPLY", "{\"buttons\":[\"Book now\"]}", "{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}");
        node(f, "start", "start", "{\"next\":\"hello\"}");
        node(f, "hello", "send_message", "{\"text\":\"Let us book your visit\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");

        assertThat(reply(FlowEngine.TEMPLATE_BUTTON + "Remind me later")).isFalse();
        assertThat(reply(FlowEngine.TEMPLATE_BUTTON + "  BOOK NOW ")).isTrue();
        verify(whatsapp).sendText(anyString(), anyString(), eq("Let us book your visit"));
        assertThat(jdbc.queryForObject("SELECT flow_id FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", UUID.class, contact)).isEqualTo(f);
    }

    @Test
    void aTapWithoutAnOpenLeadStartsNothing() {
        UUID f = flow("TEMPLATE_REPLY", "{\"buttons\":[\"Book now\"]}", "{}");
        node(f, "start", "start", "{\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'lost', lost_reason = 'PRICE' WHERE id = ?", deal);

        assertThat(reply(FlowEngine.TEMPLATE_BUTTON + "Book now")).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", Integer.class, contact)).isZero();
    }

    // ===== A rep starts a flow =====

    private UUID manualFlow(String status) {
        UUID f = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key) "
                + "VALUES (?, ?, ?, 'MANUAL', 'start') RETURNING id", UUID.class, TENANT, "Manual " + UUID.randomUUID(), status);
        node(f, "start", "start", "{\"next\":\"hello\"}");
        node(f, "hello", "send_message", "{\"text\":\"Hello from the flow\",\"next\":\"to_rep\"}");
        node(f, "to_rep", "route", "{}");
        return f;
    }

    @Test
    void theLeadsOwnerStartsAManualFlow() {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ? WHERE id = ?", RAVI, deal);
        UUID f = manualFlow("ACTIVE");
        UserRef ravi = new UserRef(RAVI, "AGENT");

        assertThat(asTenant(() -> service.startable(ravi, deal))).extracting(m -> m.get("id")).containsExactly(f);
        var started = asTenant(() -> service.startForLead(ravi, deal, f));
        assertThat(started.get("runId")).isNotNull();
        verify(whatsapp).sendText(anyString(), anyString(), eq("Hello from the flow"));
        assertThat(jdbc.queryForObject("SELECT payload->>'startedBy' FROM " + SCHEMA + ".flow_run_event WHERE event_type = 'STARTED' "
                + "AND run_id = ?", String.class, started.get("runId"))).isEqualTo(RAVI.toString());
    }

    @Test
    void aFlowIsNotStartedOutsideTheWindowOrWhenItIsNotStartable() {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ? WHERE id = ?", RAVI, deal);
        UserRef ravi = new UserRef(RAVI, "AGENT");
        UUID draft = manualFlow("DRAFT");
        assertThatThrownBy(() -> asTenant(() -> service.startForLead(ravi, deal, draft)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("flow_not_startable"));

        UUID active = manualFlow("ACTIVE");
        UserRef meena = new UserRef(MEENA, "AGENT");
        assertThatThrownBy(() -> asTenant(() -> service.startForLead(meena, deal, active)))
                .isInstanceOf(ApiException.class);   // not her lead

        closeWindow();
        assertThatThrownBy(() -> asTenant(() -> service.startForLead(ravi, deal, active)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("window_closed"));
        verify(whatsapp, never()).sendText(anyString(), anyString(), anyString());
    }

    // ===== Starters =====

    @Test
    void theBookingAndCallPermissionStartersAreValidAndTurnOn() {
        FlowDetail booking = asTenant(() -> service.create(ADMIN, new CreateBody(null, "booking", null, null)));
        FlowDetail call = asTenant(() -> service.create(ADMIN, new CreateBody(null, "call_permission", null, null)));

        assertThat(booking.issues()).noneMatch(i -> "error".equals(i.severity()));
        assertThat(call.issues()).noneMatch(i -> "error".equals(i.severity()));
        assertThat(booking.triggerType()).isEqualTo("MANUAL");
        assertThat(booking.nodes()).extracting(n -> n.type()).contains("book_appointment");
        assertThat(call.nodes()).extracting(n -> n.type()).contains("ask_call_permission", "wait_call_permission");
        assertThat(asTenant(() -> service.activate(ADMIN, call.id())).status()).isEqualTo("ACTIVE");
    }

    @Test
    void twoActiveTemplateReplyFlowsCannotStartOnTheSameButton() {
        UUID first = flow("TEMPLATE_REPLY", "{\"buttons\":[\"Book now\"]}", "{}");
        node(first, "start", "start", "{\"next\":\"to_rep\"}");
        node(first, "to_rep", "route", "{}");
        UUID second = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, trigger_config, entry_node_key) "
                + "VALUES (?, 'Second tap flow', 'DRAFT', 'TEMPLATE_REPLY', '{\"buttons\":[\"book now\"]}', 'start') RETURNING id", UUID.class, TENANT);
        node(second, "start", "start", "{\"next\":\"to_rep\"}");
        node(second, "to_rep", "route", "{}");

        assertThat(asTenant(() -> service.get(ADMIN, second)).issues()).extracting(i -> i.code()).contains("button_in_use");
    }
}
