package com.kvs.crm.inbox;

import com.kvs.crm.TestClockConfig;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.inbox.service.OutboundMessageService;
import com.kvs.crm.inbox.service.OutboundMessageService.Caller;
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
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A rep's reply: the 24-hour window, ownership, the stored row, and the first-response bookkeeping. Meta itself is mocked. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class OutboundMessageIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;

    @Autowired OutboundMessageService outbound;
    @Autowired JdbcTemplate jdbc;

    @MockBean WhatsAppClient whatsapp;

    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template");
        com.kvs.crm.routing.RoutingFixtures.tenantNumber(jdbc, "1472233762638906", true);
        UUID contact = contact(jdbc, "+919900000777", "hi");
        conversation = jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, assigned_agent_id, last_inbound_at, last_message_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, contact, com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH, RAVI, Timestamp.from(NOW.minus(Duration.ofHours(2))),
                Timestamp.from(NOW.minus(Duration.ofHours(2))));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ?, conversation_id = ? WHERE id = ?", RAVI, conversation, deal);
        jdbc.update("INSERT INTO " + SCHEMA + ".lead_routing (deal_id, tenant_id, assigned_at, sla_due_at) VALUES (?, ?, ?, ?)",
                deal, TENANT, Timestamp.from(NOW), Timestamp.from(NOW.plus(Duration.ofMinutes(5))));
        when(whatsapp.sendText(anyString(), anyString(), anyString())).thenReturn("wamid.OUT1");
    }

    @Test
    void insideWindowSendsStoresAndRecordsFirstResponse() {
        UUID messageId = TENANT_CALL(() -> outbound.sendText(conversation, new Caller(RAVI, "REP"), "Hello, how can I help?"));

        assertThat(messageId).isNotNull();
        assertThat(jdbc.queryForObject("SELECT sender_type || ':' || status || ':' || message_id FROM " + SCHEMA + ".messages WHERE id = ?",
                String.class, messageId)).isEqualTo("agent:sent:wamid.OUT1");
        assertThat(jdbc.queryForObject("SELECT sender_id FROM " + SCHEMA + ".messages WHERE id = ?", UUID.class, messageId)).isEqualTo(RAVI);
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NOT NULL FROM " + SCHEMA + ".deals WHERE id = ?", Boolean.class, deal))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT s.code FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".pipeline_stages s ON s.id = d.stage_id WHERE d.id = ?",
                String.class, deal)).isEqualTo("CONTACTED");
        assertThat(jdbc.queryForObject("SELECT sla_due_at FROM " + SCHEMA + ".lead_routing WHERE deal_id = ?", Timestamp.class, deal))
                .isNull();
    }

    @Test
    void outsideTheTwentyFourHourWindowNothingIsSent() {
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_inbound_at = ? WHERE id = ?",
                Timestamp.from(NOW.minus(Duration.ofHours(25))), conversation);

        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendText(conversation, new Caller(RAVI, "REP"), "Hi again")))
                .isInstanceOf(OutboundMessageService.OutsideWindowException.class);
        verify(whatsapp, never()).sendText(anyString(), anyString(), anyString());
    }

    @Test
    void aRepWhoIsNotAssignedCannotReply() {
        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendText(conversation, new Caller(MEENA, "REP"), "Hi")))
                .isInstanceOf(OutboundMessageService.NotAssignedException.class);
        verify(whatsapp, never()).sendText(anyString(), anyString(), anyString());
    }

    @Test
    void aManagerCanReplyToAnyConversation() {
        UUID messageId = TENANT_CALL(() -> outbound.sendText(conversation, new Caller(MANAGER, "MANAGER"), "Hi from the manager"));
        assertThat(messageId).isNotNull();
    }

    // ---- Approved templates (outside the window) ----

    @Test
    void outsideTheWindowAnApprovedTemplateIsSentWithParamsFromTheLead() {
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET last_inbound_at = ?, phone_number_id = '1472233762638906' WHERE id = ?",
                Timestamp.from(NOW.minus(Duration.ofHours(30))), conversation);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Verma' WHERE id = (SELECT contact_id FROM " + SCHEMA
                + ".conversations WHERE id = ?)", conversation);
        template("follow_up_checkin", "APPROVED", true, "Hi {{1}}, just checking in on your {{2}} enquiry.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"},"
                        + "{\"index\":2,\"source\":\"PRODUCT\",\"example\":\"Ortho\"}]");
        UUID missed = template("missed_call_callback", "APPROVED", true, "Hi {{1}}, sorry we missed your call.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"}]");
        when(whatsapp.sendTemplate(anyString(), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn("wamid.TPL1");

        var options = TENANT_CALL(() -> outbound.templates(conversation, new Caller(RAVI, "REP")));
        assertThat(options).extracting(OutboundMessageService.TemplateOption::name)
                .containsExactly("follow_up_checkin", "missed_call_callback");
        assertThat(options.get(1).preview()).isEqualTo("Hi Asha, sorry we missed your call.");

        UUID messageId = TENANT_CALL(() -> outbound.sendTemplate(conversation, new Caller(RAVI, "REP"), missed));

        verify(whatsapp).sendTemplate(eq("1472233762638906"), eq("919900000777"), eq("missed_call_callback"), eq("en"),
                eq(java.util.List.of("Asha")));
        assertThat(jdbc.queryForObject("SELECT content_type || ':' || message_id FROM " + SCHEMA + ".messages WHERE id = ?",
                String.class, messageId)).isEqualTo("template:wamid.TPL1");
        assertThat(jdbc.queryForObject("SELECT template_name FROM " + SCHEMA + ".messages WHERE id = ?", String.class, messageId))
                .isEqualTo("missed_call_callback");
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NOT NULL FROM " + SCHEMA + ".deals WHERE id = ?", Boolean.class, deal))
                .isTrue();

        // The send counts toward "most used" for the template it was sent with
        var after = TENANT_CALL(() -> outbound.templates(conversation, new Caller(RAVI, "REP")));
        assertThat(after).filteredOn(o -> o.name().equals("missed_call_callback"))
                .extracting(OutboundMessageService.TemplateOption::sentLast30Days).containsExactly(1);
        assertThat(after).filteredOn(o -> o.name().equals("follow_up_checkin"))
                .extracting(OutboundMessageService.TemplateOption::sentLast30Days).containsExactly(0);
    }

    @Test
    void pendingDisabledAndUnknownTemplatesAreNotOfferedOrSent() {
        UUID pending = template("pending_one", "PENDING", false, "Hi {{1}}.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"}]");
        UUID hidden = template("hidden_one", "APPROVED", false, "Hi {{1}}.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"}]");

        assertThat(TENANT_CALL(() -> outbound.templates(conversation, new Caller(RAVI, "REP")))).isEmpty();
        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendTemplate(conversation, new Caller(RAVI, "REP"), pending)))
                .isInstanceOf(OutboundMessageService.UnknownTemplateException.class);
        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendTemplate(conversation, new Caller(RAVI, "REP"), hidden)))
                .isInstanceOf(OutboundMessageService.UnknownTemplateException.class);
        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendTemplate(conversation, new Caller(RAVI, "REP"), UUID.randomUUID())))
                .isInstanceOf(OutboundMessageService.UnknownTemplateException.class);
        verify(whatsapp, never()).sendTemplate(anyString(), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void aRepWhoIsNotAssignedCannotSendATemplate() {
        UUID approved = template("follow_up_checkin", "APPROVED", true, "Hi {{1}}.",
                "[{\"index\":1,\"source\":\"CUSTOMER_FIRST_NAME\",\"example\":\"Asha\"}]");
        assertThatThrownBy(() -> TENANT_CALL(() -> outbound.sendTemplate(conversation, new Caller(MEENA, "REP"), approved)))
                .isInstanceOf(OutboundMessageService.NotAssignedException.class);
    }

    /** A template row of this tenant's WABA, as the sync or the editor would store it */
    private UUID template(String name, String status, boolean enabled, String body, String variables) {
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, variables, status, enabled) "
                        + "VALUES (?, '200000000000001', ?, ?, 'en', 'UTILITY', ?, CAST(? AS jsonb), ?, ?) RETURNING id",
                UUID.class, TENANT, "meta-" + name, name, body, variables, status, enabled);
    }

    private static <T> T TENANT_CALL(java.util.function.Supplier<T> call) {
        return com.kvs.core.tenancy.TenantContext.callAs(TENANT, call);
    }

    @Test
    void repliesGoOutFromTheNumberTheCustomerWroteTo() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) "
                + "VALUES ('WHATSAPP', '1000000000000001', ?, 'older') ON CONFLICT DO NOTHING", TENANT);
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET phone_number_id = '1472233762638906' WHERE id = ?", conversation);

        TENANT_CALL(() -> outbound.sendText(conversation, new Caller(RAVI, "REP"), "From the right number"));

        verify(whatsapp).sendText(eq("1472233762638906"), anyString(), anyString());
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'WHATSAPP' AND external_id = '1000000000000001'");
    }

}
