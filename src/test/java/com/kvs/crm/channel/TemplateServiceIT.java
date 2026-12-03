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
