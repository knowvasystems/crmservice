package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.WhatsAppClient;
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
import java.time.Instant;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What flows do beyond the bot (plan 16, Phase 1): asking again, Hindi texts, conditions, set_field, messages, end */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowEngineIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    /** A second branch of the tenant, for the doctor tests; it and its doctors are removed after each test */
    static final UUID OTHER_BRANCH = UUID.fromString("33333333-0000-4000-8000-000000000003");
    /** A speciality only these tests use: its product code (the slug) is PRODUCT, and no seeded doctor has it */
    static final String SPECIALITY = "Flow test care";
    static final String PRODUCT = "flow-test-care";

    @Autowired FlowEngine flows;
    @Autowired JdbcTemplate jdbc;
    @MockBean WhatsAppClient whatsapp;

    private UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES ('100000000000009', '200000000000009', 'unused-in-tests', true, (SELECT id FROM common.users WHERE email = 'admin@test'))");
        contact = contact(jdbc, "+919900000556", null);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        // Each send gets its own message id, as from Meta (messages.message_id is unique)
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.B1", "wamid.B2", "wamid.B3");
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.T1");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.L1");
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE speciality = ?", SPECIALITY);
        jdbc.update("INSERT INTO " + SCHEMA + ".branch (id, tenant_id, code, name) VALUES (?, ?, 'TEST-FLOW-OTHER', 'TEST flow other branch') "
                + "ON CONFLICT (id) DO NOTHING", OTHER_BRANCH, TENANT);
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE speciality = ?", SPECIALITY);
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE id = ?", OTHER_BRANCH);
    }

    /**
     * start → ask (Yes / No, saved as the language) → is_hindi? → yes: thanks_hi (message) → done (end); no: set product → route.
     * Asks again twice on a reply that matches nothing, then routes.
     */
    private void testFlow(String policy) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT, policy);
        node(flow, "start", "start", "{\"next\":\"ask\"}");
        node(flow, "ask", "send_buttons", "{\"text\":{\"en\":\"Hindi?\",\"hi\":\"हिन्दी?\"},\"save_to\":\"contact.language\",\"buttons\":["
                + "{\"reply_id\":\"yes\",\"title\":{\"en\":\"Yes\",\"hi\":\"हाँ\"},\"value\":\"hi\",\"next\":\"is_hindi\"},"
                + "{\"reply_id\":\"no\",\"title\":\"No\",\"value\":\"en\",\"next\":\"is_hindi\"}]}");
        node(flow, "is_hindi", "condition", "{\"subject\":\"contact.language\",\"operator\":\"equals\",\"value\":\"hi\","
                + "\"true_next\":\"thanks\",\"false_next\":\"set_product\"}");
        node(flow, "thanks", "send_message", "{\"text\":{\"en\":\"Thanks\",\"hi\":\"धन्यवाद {{contact.firstName}}\"},\"next\":\"done\"}");
        node(flow, "done", "end", "{}");
        node(flow, "set_product", "set_field", "{\"field\":\"lead.product\",\"value\":\"product-a\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    private UUID owner() {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    @Test
    void anUnknownReplyIsAskedAgainTwiceThenTheLeadIsRouted() {
        testFlow("{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":2,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, null, NOW));
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "maybe", NOW));
        assertThat(status()).isEqualTo("ACTIVE");
        verify(whatsapp, times(3)).sendButtons(anyString(), anyString(), anyString(), anyList());
        assertThat(owner()).isNull();

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, null, NOW));
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aHindiAnswerLeadsToAHindiMessageAndTheEnd() {
        testFlow("{}");
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Verma' WHERE id = ?", contact);
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "yes", NOW));

        verify(whatsapp).sendText(anyString(), anyString(), eq("धन्यवाद Asha"));
        assertThat(status()).isEqualTo("COMPLETED");
        // An end step leaves the lead where it is: not routed
        assertThat(owner()).isNull();
    }

    @Test
    void theOtherAnswerSetsAFieldAndRoutes() {
        testFlow("{}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "no", NOW));

        assertThat(jdbc.queryForObject("SELECT product FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal)).isEqualTo("product-a");
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(owner()).isNotNull();
    }

    @Test
    void aRunWaitsForItsFlowsTimeout() {
        testFlow("{\"timeoutMinutes\":10}");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        assertThat(TenantContext.callAs(TENANT, () -> flows.expireStale(NOW.plusSeconds(9 * 60)))).isZero();
        assertThat(TenantContext.callAs(TENANT, () -> flows.expireStale(NOW.plusSeconds(11 * 60)))).isEqualTo(1);
        assertThat(status()).isEqualTo("TIMED_OUT");
        assertThat(owner()).isNotNull();
    }

    @Test
    void withoutAnActiveFlowNothingStarts() {
        assertThat(TenantContext.callAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW))).isFalse();
    }

    // ---- doctors: a doctor works at one branch, so a lead only sees and gets the doctors of its own branch ----

    /** start → the doctors of the lead's product (save_to lead.doctor), then route */
    private void doctorFlow(String whenOne) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Doctor test flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"ask_doctor\"}");
        node(flow, "ask_doctor", "send_list", "{\"source\":\"doctors\",\"save_to\":\"lead.doctor\",\"when_one\":\"" + whenOne
                + "\",\"text\":{\"en\":\"Which doctor?\"},\"next\":\"route\",\"empty_next\":\"route\"}");
        node(flow, "route", "route", "{}");
    }

    private UUID doctorAt(UUID branch, String name) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                + "VALUES (?, ?, ?, '{en}', 15, 500.00, true, ?) RETURNING id", UUID.class, TENANT, name, SPECIALITY, branch);
    }

    private UUID doctorOf() {
        return jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    @Test
    void aDoctorAtAnotherBranchIsNotOfferedToTheLead() {
        UUID here = doctorAt(MAIN_BRANCH, "Dr Flow Here");
        doctorAt(OTHER_BRANCH, "Dr Flow Elsewhere");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET product = ? WHERE id = ?", PRODUCT, deal);
        doctorFlow("pick");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        // Only the doctor at the lead's branch is in the list, so "pick" takes that one without a question
        assertThat(doctorOf()).isEqualTo(here);
        assertThat(status()).isEqualTo("ROUTED");
        // Nobody holds the product's skill, so routing relaxes the skill rule: the lead still gets an owner
        assertThat(owner()).isNotNull();
    }

    @Test
    void aCraftedReplyNamingADoctorAtAnotherBranchIsNotSaved() {
        doctorAt(MAIN_BRANCH, "Dr Flow Here");
        UUID elsewhere = doctorAt(OTHER_BRANCH, "Dr Flow Elsewhere");
        jdbc.update("UPDATE " + SCHEMA + ".deals SET product = ? WHERE id = ?", PRODUCT, deal);
        doctorFlow("ask");
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        assertThat(status()).isEqualTo("ACTIVE");

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "doc:" + elsewhere, NOW));

        // The reply's doctor is checked where it is saved: not at this branch, so the lead keeps no doctor and goes on
        assertThat(doctorOf()).isNull();
        assertThat(status()).isEqualTo("ROUTED");
    }
}
