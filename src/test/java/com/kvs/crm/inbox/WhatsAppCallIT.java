package com.kvs.crm.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** WhatsApp voice calls (plan 11, Phase 1) on the real test database. Meta is mocked; the payloads follow Meta's documented shape. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class WhatsAppCallIT {

    static final String PNID = "1234567890";
    static final String CALLER = "919900000777";
    static final UserRef REP_RAVI = new UserRef(RAVI, "REP");
    static final UserRef REP_MEENA = new UserRef(MEENA, "REP");

    @Autowired WhatsAppCallService calls;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @MockBean MetaGraph meta;
    @MockBean ChannelSettings settings;

    @BeforeEach
    void reset() {
        cleanLeads(jdbc);
        when(settings.accessToken(anyString())).thenReturn("test-token");
    }

    private JsonNode value(String callJson) throws Exception {
        return json.readTree("""
                {"messaging_product":"whatsapp","metadata":{"display_phone_number":"15550000000","phone_number_id":"%s"},
                 "contacts":[{"profile":{"name":"Caller Test"},"wa_id":"%s"}],
                 "calls":[%s]}""".formatted(PNID, CALLER, callJson));
    }

    private void webhook(String callJson) throws Exception {
        JsonNode value = value(callJson);
        TenantContext.runAs(TENANT, () -> calls.onWebhook(value.path("calls").path(0), value, PNID));
    }

    private void connect(String id) throws Exception {
        webhook("""
                {"id":"%s","to":"15550000000","from":"%s","event":"connect","direction":"USER_INITIATED","timestamp":"1801000000",
                 "session":{"sdp_type":"offer","sdp":"v=0 offer"}}""".formatted(id, CALLER));
    }

    private void terminate(String id, String extra) throws Exception {
        webhook("""
                {"id":"%s","to":"15550000000","from":"%s","event":"terminate","direction":"USER_INITIATED","timestamp":"1801000100",
                 "status":"COMPLETED"%s}""".formatted(id, CALLER, extra));
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_call WHERE id = ?", String.class, id);
    }

    private UUID dealOf(String id) {
        return jdbc.queryForObject("SELECT deal_id FROM " + SCHEMA + ".whatsapp_call WHERE id = ?", UUID.class, id);
    }

    @Test
    void aCallInOpensTheLeadAndRingsWithTheOffer() throws Exception {
        connect("wacid.A1");

        assertThat(status("wacid.A1")).isEqualTo("RINGING");
        UUID deal = dealOf("wacid.A1");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isNull();
        assertThat(jdbc.queryForObject("SELECT c.name FROM " + SCHEMA + ".contacts c JOIN " + SCHEMA + ".deals d ON d.contact_id = c.id WHERE d.id = ?",
                String.class, deal)).isEqualTo("Caller Test");
        // every rep is online and at the main branch, so a rep sees it ringing with the offer
        var ringing = TenantContext.callAs(TENANT, () -> calls.ringing(REP_RAVI));
        assertThat(ringing).hasSize(1);
        assertThat(ringing.get(0).get("sdp")).isEqualTo("v=0 offer");

        connect("wacid.A1"); // a second delivery changes nothing
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".whatsapp_call", Integer.class)).isEqualTo(1);
    }

    @Test
    void theFirstToAnswerTakesTheCallAndTheLead() throws Exception {
        connect("wacid.B1");

        TenantContext.callAs(TENANT, () -> calls.answer(REP_MEENA, "wacid.B1", "v=0 answer"));

        verify(meta).answerCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.B1"), eq("pre_accept"), eq("v=0 answer"));
        verify(meta).answerCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.B1"), eq("accept"), eq("v=0 answer"));
        assertThat(status("wacid.B1")).isEqualTo("ANSWERED");
        UUID deal = dealOf("wacid.B1");
        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isEqualTo(MEENA);
        assertThat(jdbc.queryForObject("SELECT reason FROM " + SCHEMA + ".assignment WHERE deal_id = ?", String.class, deal)).isEqualTo("CALL_ANSWERED");

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.B1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_not_ringing");
    }

    @Test
    void anAnswerWhatsAppRefusesLeavesTheCallRinging() throws Exception {
        connect("wacid.C1");
        doThrow(new MetaCallException(new MetaError("pre_accept", 138000, null, null, "Call is no longer ringing")))
                .when(meta).answerCall(anyString(), anyString(), anyString(), anyString(), eq("pre_accept"), anyString());

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.C1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_failed");
        assertThat(status("wacid.C1")).isEqualTo("RINGING");
    }

    @Test
    void anAnsweredCallEndsWithMetasDuration() throws Exception {
        connect("wacid.D1");
        TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.D1", "v=0 answer"));

        terminate("wacid.D1", ",\"duration\":42");

        assertThat(status("wacid.D1")).isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT duration_sec FROM " + SCHEMA + ".whatsapp_call WHERE id = 'wacid.D1'", Integer.class)).isEqualTo(42);
    }

    @Test
    void hangingUpTellsMetaAndEndsTheCall() throws Exception {
        connect("wacid.E1");
        TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.E1", "v=0 answer"));

        assertThatThrownBy(() -> TenantContext.runAs(TENANT, () -> calls.hangup(REP_MEENA, "wacid.E1")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("not_your_call");
        TenantContext.runAs(TENANT, () -> calls.hangup(REP_RAVI, "wacid.E1"));

        verify(meta).endCall(anyString(), eq("test-token"), eq(PNID), eq("wacid.E1"), eq("terminate"));
        assertThat(status("wacid.E1")).isEqualTo("ENDED");
    }

    @Test
    void anUnansweredCallIsMissedRoutedAndGetsACallbackTask() throws Exception {
        connect("wacid.F1");

        terminate("wacid.F1", "");

        assertThat(status("wacid.F1")).isEqualTo("MISSED");
        UUID deal = dealOf("wacid.F1");
        UUID owner = jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
        assertThat(owner).isNotNull(); // Monday 11:00 IST, reps in shift: routing picked one
        assertThat(jdbc.queryForObject("SELECT owner_id FROM " + SCHEMA + ".task WHERE deal_id = ? AND type = 'CALLBACK'", UUID.class, deal))
                .isEqualTo(owner);
        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> calls.answer(REP_RAVI, "wacid.F1", "v=0 answer")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("call_not_ringing");
    }
}
