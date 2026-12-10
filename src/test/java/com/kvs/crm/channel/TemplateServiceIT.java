package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.TemplateRequest;
import com.kvs.crm.channel.service.TemplateService.Variable;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Template status from Meta, the rules for approval and sending, and the checks on a new template. Meta is not called here. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class TemplateServiceIT {

    static final String WABA = "200000000000001";

    @Autowired TemplateService templates;
    @Autowired JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();
    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template");
        com.kvs.crm.routing.RoutingFixtures.tenantNumber(jdbc, "1472233762638906", true);
        // Another test's number may be left as the default: templates belong to the default number's account
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET is_default = (phone_number_id = '1472233762638906')");
    }

    @Test
    void aStatusWebhookMovesTheTemplateByItsMetaId() throws Exception {
        UUID id = insert("order_ready", "PENDING", "100");

        var value = json.readTree("{\"message_template_id\": 100, \"event\": \"APPROVED\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_template WHERE id = ?", String.class, id))
                .isEqualTo("APPROVED");
    }

    @Test
    void aRejectionKeepsMetasReason() throws Exception {
        UUID id = insert("order_ready", "PENDING", "101");

        var value = json.readTree("{\"message_template_id\": 101, \"event\": \"REJECTED\", \"reason\": \"INVALID_FORMAT\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status || ':' || rejected_reason FROM " + SCHEMA + ".whatsapp_template WHERE id = ?",
                String.class, id)).isEqualTo("REJECTED:INVALID_FORMAT");
    }

    @Test
    void aStatusWeDoNotTrackIsIgnored() throws Exception {
        UUID id = insert("order_ready", "PENDING", "102");

        var value = json.readTree("{\"message_template_id\": 102, \"event\": \"FLAGGED\"}");
        TENANT_RUN(() -> templates.onWebhook(WABA, value));

        assertThat(jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".whatsapp_template WHERE id = ?", String.class, id))
                .isEqualTo("PENDING");
    }

    @Test
    void aTemplateThatIsNotApprovedCannotBeShownToReps() {
        UUID pending = insert("order_ready", "PENDING", "103");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.enable(admin, pending, true)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aTemplateMustUseEveryVariableItNames() {
        var request = new TemplateRequest("order_ready", "en", null, "Hi {{1}}, your order is ready.", null, List.of(), "UTILITY", List.of(), null);

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.save(admin, null, request)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aValidTemplateIsSavedAsADraftWithItsVariables() {
        var request = new TemplateRequest("order_ready", "en", null, "Hi {{1}}, your order is ready.", null,
                List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha")), "MARKETING", List.of(), null);

        var saved = TENANT_CALL(() -> templates.save(admin, null, request));

        assertThat(saved.status()).isEqualTo("DRAFT");
        assertThat(saved.category()).isEqualTo("MARKETING");
        assertThat(saved.wabaId()).isEqualTo(WABA);
        assertThat(saved.variables()).extracting(Variable::source).containsExactly("CUSTOMER_FIRST_NAME");
    }

    @Test
    void anApprovedTemplateFromMetaCanGetItsVariablesAndThenBeShown() {
        UUID id = insert("order_ready", "APPROVED", "104");
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.enable(admin, id, true))).isInstanceOf(ApiException.class);

        TENANT_CALL(() -> templates.setVariables(admin, id, List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha"))));
        var shown = TENANT_CALL(() -> templates.enable(admin, id, true));

        assertThat(shown.enabled()).isTrue();
        assertThat(shown.variables()).extracting(Variable::source).containsExactly("CUSTOMER_FIRST_NAME");
    }

    @Test
    void variablesCannotBeSetOnATemplateThatIsNotApproved() {
        UUID pending = insert("order_ready", "PENDING", "105");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, pending,
                List.of(new Variable(1, "CUSTOMER_FIRST_NAME", "Asha")))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void variablesMustMatchTheBodyPlaceholders() {
        UUID id = insert("order_ready", "APPROVED", "106");

        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, id, List.of())))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> TENANT_CALL(() -> templates.setVariables(admin, id,
                List.of(new Variable(2, "PRODUCT", "Ayurveda")))))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void anAppointmentSourceIsAcceptedAndSentOnlyWhenTheLeadHasAnAppointment() {
        UUID id = insert("order_ready", "APPROVED", "107");
        TENANT_CALL(() -> templates.setVariables(admin, id, List.of(new Variable(1, "APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM"))));
        var template = TENANT_CALL(() -> templates.list(admin)).stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();

        assertThat(templates.needsAppointment(template, java.util.Map.of())).isTrue();
        assertThat(templates.needsAppointment(template, java.util.Map.of("APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM"))).isFalse();
        assertThat(templates.fill(template, java.util.Map.of("APPOINTMENT_DATETIME", "5 Dec 2026, 10:30 AM")).params())
                .containsExactly("5 Dec 2026, 10:30 AM");
    }

    @Test
    void theAppointmentTimeIsShownInClinicTimeAndTheReferenceIsEightCharacters() {
        assertThat(TemplateService.appointmentDateTime(Instant.parse("2026-12-05T05:00:00Z"))).isEqualTo("5 Dec 2026, 10:30 AM");
        assertThat(TemplateService.appointmentRef(UUID.fromString("3f9a1c2b-0000-4000-8000-000000000000"))).isEqualTo("3F9A1C2B");
    }

    private UUID insert(String name, String status, String metaId) {
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".whatsapp_template (tenant_id, waba_id, meta_id, name, language, category, body, variables, status, enabled) "
                        + "VALUES (?, ?, ?, ?, 'en', 'UTILITY', 'Hi {{1}}.', CAST('[]' AS jsonb), ?, false) RETURNING id",
                UUID.class, TENANT, WABA, metaId, name, status);
    }

    private static <T> T TENANT_CALL(java.util.function.Supplier<T> call) {
        return TenantContext.callAs(TENANT, call);
    }

    private static void TENANT_RUN(Runnable call) {
        TenantContext.runAs(TENANT, call);
    }
}
