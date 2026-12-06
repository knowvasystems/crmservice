package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.WhatsAppClient;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * One complete new-lead flow, run from start to route through the real engine (QA: flow end to end).
 *
 * start → welcome (message, English) → language (buttons: English / Hindi, saved to contact.language)
 *       → product (list, Hindi for a Hindi customer) → route to rep.
 *
 * WhatsApp is mocked, so nothing reaches a phone. The test checks the messages in order, the saved answers, the
 * language of each text, the run's events and that the lead was routed to a rep.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowEndToEndIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;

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
        contact = contact(jdbc, "+919900000557", null);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        // Every send gets its own message id, as from Meta
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.B1");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.L1");
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.T1");
        insertEndToEndFlow();
    }

    /** The whole flow, as the editor would save it: one row per step, texts in English and Hindi where a customer reads them */
    private void insertEndToEndFlow() {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'E2E lead flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST('{}' AS jsonb)) RETURNING id", UUID.class, TENANT);
        node(flow, "start", "start", "{\"next\":\"welcome\"}");
        node(flow, "welcome", "send_message", "{\"text\":{\"en\":\"Welcome to our clinic\",\"hi\":\"हमारे क्लिनिक में आपका स्वागत है\"},\"next\":\"language\"}");
        node(flow, "language", "send_buttons", "{\"text\":{\"en\":\"Which language would you like?\",\"hi\":\"आप कौन सी भाषा पसंद करेंगे?\"},"
                + "\"save_to\":\"contact.language\",\"buttons\":["
                + "{\"reply_id\":\"lang:en\",\"title\":{\"en\":\"English\",\"hi\":\"अंग्रेज़ी\"},\"value\":\"en\",\"next\":\"product\"},"
                + "{\"reply_id\":\"lang:hi\",\"title\":{\"en\":\"Hindi\",\"hi\":\"हिन्दी\"},\"value\":\"hi\",\"next\":\"product\"}]}");
        node(flow, "product", "send_list", "{\"source\":\"static\",\"save_to\":\"lead.product\",\"next\":\"route\","
                + "\"text\":{\"en\":\"Which product are you interested in?\",\"hi\":\"आप किस उत्पाद में रुचि रखते हैं?\"},"
                + "\"button_label\":{\"en\":\"Choose\",\"hi\":\"चुनें\"},\"rows\":["
                + "{\"reply_id\":\"prod:product-a\",\"title\":{\"en\":\"Product A\",\"hi\":\"उत्पाद A\"},\"value\":\"product-a\"},"
                + "{\"reply_id\":\"prod:product-b\",\"title\":{\"en\":\"Product B\",\"hi\":\"उत्पाद B\"},\"value\":\"product-b\"}]}");
        node(flow, "route", "route", "{}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    /** The list rows are the two products, by id and title (the row's other fields are not part of the flow's text) */
    private static boolean rowsAre(List<Map<String, String>> rows, String titleA, String titleB) {
        return rows.stream().map(r -> r.get("id")).toList().equals(List.of("prod:product-a", "prod:product-b"))
                && rows.stream().map(r -> r.get("title")).toList().equals(List.of(titleA, titleB));
    }

    private Map<String, Object> run() {
        return jdbc.queryForMap("SELECT id, status, end_reason, current_node_key FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", contact);
    }

    private List<String> events(Object runId) {
        return jdbc.queryForList("SELECT event_type FROM " + SCHEMA + ".flow_run_event WHERE run_id = ? ORDER BY id", String.class, runId);
    }

    @Test
    void aHindiCustomerIsWelcomedAskedAndRoutedToARep() {
        TenantContext.runAs(TENANT, () -> assertThat(flows.startNewLead(contact, deal, conversation, NOW)).isTrue());

        // The welcome message and the language question go out before the customer has said anything
        verify(whatsapp).sendText(anyString(), anyString(), eq("Welcome to our clinic"));
        verify(whatsapp).sendButtons(anyString(), anyString(), eq("Which language would you like?"), anyList());
        assertThat(run().get("current_node_key")).isEqualTo("language");

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "lang:hi", NOW));
        assertThat(jdbc.queryForObject("SELECT language FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact))
                .isEqualTo("hi");

        // From here the customer reads Hindi: the list question and its rows are in Hindi
        verify(whatsapp).sendList(anyString(), anyString(), eq("आप किस उत्पाद में रुचि रखते हैं?"), eq("चुनें"),
                argThat((List<Map<String, String>> rows) -> rowsAre(rows, "उत्पाद A", "उत्पाद B")));
        assertThat(run().get("current_node_key")).isEqualTo("product");

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "prod:product-a", NOW));

        assertThat(jdbc.queryForObject("SELECT product FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal))
                .isEqualTo("product-a");
        assertThat(run().get("status")).isEqualTo("ROUTED");
        assertThat(run().get("end_reason")).isEqualTo("route");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isNotNull();

        // The messages went out in order, once each
        var order = inOrder(whatsapp);
        order.verify(whatsapp).sendText(anyString(), anyString(), eq("Welcome to our clinic"));
        order.verify(whatsapp).sendButtons(anyString(), anyString(), eq("Which language would you like?"), anyList());
        order.verify(whatsapp).sendList(anyString(), anyString(), eq("आप किस उत्पाद में रुचि रखते हैं?"), eq("चुनें"), anyList());
        verify(whatsapp, never()).sendButtons(anyString(), anyString(), eq("आप कौन सी भाषा पसंद करेंगे?"), anyList());

        assertThat(events(run().get("id"))).startsWith("STARTED", "SENT", "SENT", "REPLY", "SAVED", "SENT", "REPLY", "SAVED", "ROUTED");
    }

    @Test
    void anEnglishCustomerGetsEnglishAndRoutedWithTheOtherProduct() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "lang:en", NOW));

        verify(whatsapp).sendList(anyString(), anyString(), eq("Which product are you interested in?"), eq("Choose"),
                argThat((List<Map<String, String>> rows) -> rowsAre(rows, "Product A", "Product B")));

        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, "prod:product-b", NOW));

        assertThat(jdbc.queryForObject("SELECT product FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal))
                .isEqualTo("product-b");
        assertThat(run().get("status")).isEqualTo("ROUTED");
    }

    @Test
    void aRunWaitsForTheCustomerOnItsQuestion() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        assertThat(run().get("current_node_key")).isEqualTo("language");
        // Nothing answers the language question: the run stays on that step, not routed
        assertThat(run().get("status")).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isNull();
    }
}
