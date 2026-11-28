package com.kvs.crm.exotel;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.analytic.KpiService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exotel dial list, missed and answered calls, and the KPI page's numbers, on the real database */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class ExotelIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String EXOPHONE = "912200000001";
    static final String CUSTOMER = "919811111111";
    static final UserRef MANAGER_USER = new UserRef(MANAGER, "MANAGER");
    static final UserRef REP_USER = new UserRef(RAVI, "REP");
    static final List<UUID> REPS = List.of(RAVI, MEENA, KIRAN, DIVYA);

    @Autowired ExotelDialService dial;
    @Autowired ExotelPassthruService passthru;
    @Autowired KpiService kpis;
    @Autowired JdbcTemplate jdbc;

    private final Map<UUID, String> originalPhones = new HashMap<>();

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES ('EXOTEL', ?, ?, 'test ExoPhone') "
                + "ON CONFLICT DO NOTHING", EXOPHONE, TENANT);
        int n = 0;
        for (UUID rep : REPS) {
            originalPhones.put(rep, jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, rep));
            jdbc.update("UPDATE common.users SET phone_e164 = ? WHERE id = ?", "+9199900000" + (++n), rep);
        }
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id = ?", EXOPHONE);
        originalPhones.forEach((rep, phone) ->
                jdbc.update("UPDATE common.users SET phone_e164 = ? WHERE id = ?", phone, rep));
    }

    private Map<String, String> connectParams(String callSid) {
        return Map.of("CallSid", callSid, "From", "+" + CUSTOMER, "To", EXOPHONE);
    }

    private UUID owner() {
        return jdbc.queryForObject("SELECT d.assigned_to FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".contacts c "
                + "ON c.id = d.contact_id WHERE c.phone_normalized = ?", UUID.class, CUSTOMER);
    }

    private String phoneOf(UUID rep) {
        return jdbc.queryForObject("SELECT phone_e164 FROM common.users WHERE id = ?", String.class, rep);
    }

    private Map<String, String> passthruParams(String callSid, String status, String duration, UUID answeredBy) {
        Map<String, String> p = new HashMap<>();
        p.put("CallSid", callSid);
        p.put("From", "+" + CUSTOMER);
        p.put("To", EXOPHONE);
        p.put("DialCallStatus", status);
        p.put("DialCallDuration", duration);
        if (answeredBy != null) {
            p.put("DialWhomNumber", phoneOf(answeredBy));
        }
        return p;
    }

    @Test
    void connectOpensACallLeadAndRingsOwnerThenTwoOthers() {
        String list = TenantContext.callAs(TENANT, () -> dial.dialList(connectParams("sid-connect-1"), NOW));

        String[] numbers = list.split(",");
        assertThat(numbers).hasSize(3);
        assertThat(numbers).doesNotHaveDuplicates();
        assertThat(numbers[0]).isEqualTo(phoneOf(owner()));
        assertThat(jdbc.queryForObject("SELECT channel FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".contacts c "
                + "ON c.id = d.contact_id WHERE c.phone_normalized = ?", String.class, CUSTOMER)).isEqualTo("CALL");
    }

    @Test
    void missedCallCreatesACallbackTaskAndALogEvenWhenTheTemplateCannotBeSent() {
        TenantContext.callAs(TENANT, () -> dial.dialList(connectParams("sid-missed-1"), NOW));
        UUID owner = owner();

        TenantContext.runAs(TENANT, () -> passthru.apply(passthruParams("sid-missed-1", "no-answer", "0", null), NOW));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".call_log WHERE exotel_call_sid = 'sid-missed-1' "
                + "AND answered_by IS NULL", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".task WHERE owner_id = ? AND type = 'CALLBACK' "
                + "AND due_at = ?::timestamptz + interval '15 minutes'", Integer.class, owner, NOW.toString())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".alert WHERE type = 'INTEGRATION_ERROR'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void answeredCallMovesTheLeadToTheRepWhoAnsweredAndARepeatChangesNothing() {
        TenantContext.callAs(TENANT, () -> dial.dialList(connectParams("sid-answered-1"), NOW));
        UUID owner = owner();
        UUID answering = REPS.stream().filter(r -> !r.equals(owner)).findFirst().orElseThrow();

        TenantContext.runAs(TENANT, () -> {
            passthru.apply(passthruParams("sid-answered-1", "completed", "42", answering), NOW);
            passthru.apply(passthruParams("sid-answered-1", "completed", "42", answering), NOW);
        });

        assertThat(jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals d JOIN " + SCHEMA + ".contacts c "
                + "ON c.id = d.contact_id WHERE c.phone_normalized = ?", UUID.class, CUSTOMER)).isEqualTo(answering);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".assignment WHERE reason = 'CALL_ANSWERED'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".call_log WHERE answered_by = ?", Integer.class, answering))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT first_response_at IS NOT NULL FROM " + SCHEMA + ".deals d JOIN " + SCHEMA
                + ".contacts c ON c.id = d.contact_id WHERE c.phone_normalized = ?", Boolean.class, CUSTOMER)).isTrue();
    }

    @Test
    void kpisAreForManagersOnly() {
        TenantContext.callAs(TENANT, () -> dial.dialList(connectParams("sid-kpi-1"), NOW));
        Instant from = NOW.minus(Duration.ofDays(7));

        var board = TenantContext.callAs(TENANT, () -> kpis.kpis(MANAGER_USER, from, NOW.plus(Duration.ofHours(1))));
        assertThat((List<?>) board.get("load")).hasSizeGreaterThanOrEqualTo(4);
        assertThat(board).containsKeys("medianFirstResponseMin", "autoAssignPct", "sla", "missedCalls", "funnel");

        assertThatThrownBy(() -> TenantContext.callAs(TENANT, () -> kpis.kpis(REP_USER, from, NOW)))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("managers_only");
    }
}
