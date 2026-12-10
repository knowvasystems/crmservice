package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.channel.service.WhatsAppClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The collect_input step (plan 16, "Free-text answers"): a typed size and delivery address are saved on the lead and
 * repeated in the next message; a text that fails the check, a tap or a photo is asked again, then routed; the run's
 * events never hold the typed text. WhatsApp is mocked: nothing reaches a phone.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowCollectInputIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String ADDRESS = "12 MG Road, Indiranagar, Bengaluru 560038";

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
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.T1", "wamid.T2", "wamid.T3", "wamid.T4", "wamid.T5", "wamid.T6");
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.B1");

        // start → ask_size (typed, lead.size) → ask_address (typed, lead.address, 10 characters at least) → thanks → route.
        // An answer the step does not accept is asked again once, then the lead goes to a rep.
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Typed answers', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT,
                "{\"onUnknownReply\":\"REPROMPT\",\"maxReprompts\":1,\"timeoutMinutes\":10,\"onExhaust\":\"ROUTE\"}");
        node(flow, "start", "start", "{\"next\":\"ask_size\"}");
        node(flow, "ask_size", "collect_input", "{\"text\":\"Which size?\",\"save_to\":\"lead.size\",\"next\":\"ask_address\"}");
        node(flow, "ask_address", "collect_input", "{\"text\":\"Where should we deliver?\",\"save_to\":\"lead.address\",\"min_length\":10,\"next\":\"thanks\"}");
        node(flow, "thanks", "send_message", "{\"text\":\"Size {{lead.size}}, to {{lead.address}}\",\"next\":\"to_rep\"}");
        node(flow, "to_rep", "route", "{}");
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private void start() {
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
    }

    private void reply(String replyId, String text) {
        TenantContext.runAs(TENANT, () -> flows.onCustomerReply(contact, replyId, text, NOW));
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    private String current() {
        return jdbc.queryForObject("SELECT current_node_key FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    private String dealText(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal);
    }

    private List<String> sentTexts() {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(whatsapp, atLeastOnce()).sendText(anyString(), anyString(), body.capture());
        return body.getAllValues();
    }

    @Test
    void aTypedSizeAndAddressAreSavedOnTheLeadAndRepeatedBack() {
        start();
        assertThat(current()).isEqualTo("ask_size");

        reply(null, "  XL  ");
        assertThat(current()).isEqualTo("ask_address");
        reply(null, ADDRESS);

        assertThat(dealText("size")).isEqualTo("XL");
        assertThat(dealText("delivery_address")).isEqualTo(ADDRESS);
        assertThat(sentTexts()).containsExactly("Which size?", "Where should we deliver?", "Size XL, to " + ADDRESS);
        assertThat(status()).isEqualTo("ROUTED");
        assertThat(dealText("assigned_to::text")).isNotNull();
    }

    @Test
    void theRunsEventsHoldTheLengthOfATypedAnswerNotItsText() {
        start();
        reply(null, "XL");
        reply(null, ADDRESS);

        List<String> payloads = jdbc.queryForList("SELECT e.payload::text FROM " + SCHEMA + ".flow_run_event e JOIN " + SCHEMA
                + ".flow_run r ON r.id = e.run_id WHERE r.contact_id = ?", String.class, contact);
        assertThat(payloads).noneMatch(p -> p.contains("MG Road") || p.contains("\"XL\""));
        assertThat(payloads).anyMatch(p -> p.contains("\"field\": \"lead.address\"") && p.contains("\"length\": " + ADDRESS.length()));
    }

    @Test
    void aTextOverTheLimitIsAskedAgainAndTheFieldStaysAsItWas() {
        start();
        reply(null, "x".repeat(41));

        assertThat(dealText("size")).isNull();
        assertThat(current()).isEqualTo("ask_size");
        assertThat(sentTexts()).containsExactly("Which size?", "Which size?");

        reply(null, "M");
        assertThat(dealText("size")).isEqualTo("M");
        assertThat(current()).isEqualTo("ask_address");
    }

    @Test
    void anAddressShorterThanTheMinimumIsAskedAgain() {
        start();
        reply(null, "L");
        reply(null, "Home");

        assertThat(dealText("delivery_address")).isNull();
        assertThat(current()).isEqualTo("ask_address");
    }

    @Test
    void aTapOrAPhotoIsNotAnAnswerAndTheLeadIsRoutedWhenAskedTooOften() {
        start();
        reply("btn_1", "XL");   // a tap carries its title as text: not an answer
        assertThat(dealText("size")).isNull();
        assertThat(status()).isEqualTo("ACTIVE");

        reply(null, null);      // a photo or a sticker has no text
        assertThat(dealText("size")).isNull();
        assertThat(status()).isEqualTo("ROUTED");
        verify(whatsapp, times(2)).sendText(anyString(), anyString(), anyString());
    }
}
