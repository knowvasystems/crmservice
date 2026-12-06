package com.kvs.crm;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.core.tenancy.TenantJobs;
import com.kvs.core.tenancy.TenantSchemaRegistry;
import com.kvs.core.tenancy.TenantSchemaResolver;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.ExotelSettingsService;
import com.kvs.crm.channel.service.SignatureVerifier;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.exotel.ExotelGuard;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tenants from the database (docs/plans/18-second-tenant.md, S3, decision D3): a tenant added to common.tenant_schemas is
 * routed by the next registry refresh with no restart; a tenant paused in common.tenants is refused, its jobs and webhooks
 * stop, and resuming it undoes that; the database refuses a malformed registry row. A scratch tenant (schema scratchr, built
 * from database/master/03_tenant_schema.sql, dropped at the end) stands in for the second tenant.
 *
 * <p>The refresh interval is an hour here, so the only refreshes are the one at startup and the ones this test calls: nothing
 * changes under an assertion. The scratch tenant is added after the application has started, which is the point.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"kvs.tenancy.registry-refresh-seconds=3600", "crm.public-url=https://crm.example.test"})
@ActiveProfiles("test")
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class TenantRegistryIT {

    static final String TENANT_A = RoutingFixtures.TENANT;
    static final String TENANT_R = "c0000000-0000-4000-8000-0000000000c3";
    static final String SCHEMA_R = "scratchr";
    static final String EMAIL_R = "new-admin@reg.example.test";
    static final String SECRET_R = "sentinel-secret-of-tenant-r-5b1d";
    static final String BINDINGS = "/api/v1/channel/templates/bindings";

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired AuthService auth;
    @Autowired TenantSchemaRegistry registry;
    @Autowired TenantSchemaResolver resolver;
    @Autowired TenantJobs tenantJobs;
    @Autowired ExotelGuard exotel;
    @Autowired SignatureVerifier verifier;
    @Autowired ChannelSettings settings;
    @Autowired WhatsAppAppSettingsService appSettings;
    @Autowired ExotelSettingsService exotelSettings;

    private static String testDbUrl() {
        String url = System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/wacrm_test");
        if (!url.contains("_test")) {
            throw new IllegalStateException("This test builds and drops a schema: it runs only against a *_test database, not " + url);
        }
        return url;
    }

    @BeforeAll
    static void createScratchSchema() throws Exception {
        try (Connection c = DriverManager.getConnection(testDbUrl(), System.getenv().getOrDefault("DB_USERNAME", "postgres"), System.getenv("DB_PASSWORD"));
             Statement st = c.createStatement()) {
            String sql = Files.readString(Path.of("..", "database", "master", "03_tenant_schema.sql"))
                    .replace("__TENANT_SCHEMA__", SCHEMA_R).replace("__TENANT_ID__", TENANT_R);
            st.execute("DROP SCHEMA IF EXISTS " + SCHEMA_R + " CASCADE");
            st.execute(sql);
        }
    }

    @AfterAll
    static void dropScratchSchema() throws Exception {
        try (Connection c = DriverManager.getConnection(testDbUrl(), System.getenv().getOrDefault("DB_USERNAME", "postgres"), System.getenv("DB_PASSWORD"));
             Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + SCHEMA_R + " CASCADE");
        }
    }

    @BeforeEach
    void startClean() {
        clean();
    }

    @AfterEach
    void leaveNothing() {
        clean();
    }

    private void clean() {
        jdbc.update("DELETE FROM common.users WHERE email LIKE 'new-%@reg.example.test'");
        jdbc.update("DELETE FROM " + SCHEMA_R + ".channel_secret");
        jdbc.update("DELETE FROM " + SCHEMA_R + ".settings_audit");
        jdbc.update("DELETE FROM common.tenant_schemas WHERE tenant_id = ?", TENANT_R);   // its common.tenants row goes with it
        jdbc.update("UPDATE common.tenants SET status = 'ACTIVE', status_note = NULL");
        registry.refresh();
        settings.invalidate();
    }

    /** What onboard-tenant.ps1 does for the registry: the row, and the "not paused" row. The schema already exists. */
    private void register() {
        jdbc.update("INSERT INTO common.tenant_schemas (tenant_id, schema_name, status, activated_at, display_name) "
                + "VALUES (?, ?, 'ACTIVE', now(), 'Reg Clinic')", TENANT_R, SCHEMA_R);
        jdbc.update("INSERT INTO common.tenants (tenant_id) VALUES (?)", TENANT_R);
    }

    private UUID newAdmin() {
        // The password hash of the seeded admin@test (Password@123), so the sign-in is a real one
        return jdbc.queryForObject("INSERT INTO common.users (tenant_id, name, email, password_hash, role) "
                + "SELECT ?, 'Reg Admin', ?, password_hash, 'ADMIN' FROM common.users WHERE email = 'admin@test' RETURNING id",
                UUID.class, TENANT_R, EMAIL_R);
    }

    private ResponseEntity<String> get(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(BINDINGS, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private String tokenOf(String email) {
        return auth.login(email, "Password@123").accessToken();
    }

    private List<String> tenantsVisitedByAJob() {
        List<String> visited = new ArrayList<>();
        tenantJobs.forEachSchool("registry-test", visited::add);
        return visited;
    }

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void aTenantAddedToTheRegistryIsRoutedByTheNextRefreshWithNoRestart() {
        register();
        newAdmin();
        String token = tokenOf(EMAIL_R);

        // The application started without this tenant, and has not looked at the table since
        assertThat(resolver.knows(TENANT_R)).isFalse();
        ResponseEntity<String> before = get(token);
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(before.getBody()).contains("SCHOOL_NOT_CONFIGURED");

        registry.refresh();   // what the 30-second timer does

        assertThat(resolver.schemaFor(TENANT_R)).contains(SCHEMA_R);
        ResponseEntity<String> after = get(token);
        assertThat(after.getStatusCode()).as(after.getBody()).isEqualTo(HttpStatus.OK);
        // The first tenant is still routed to its own schema
        assertThat(resolver.schemaFor(TENANT_A)).contains("acmedata");
        assertThat(tenantsVisitedByAJob()).contains(TENANT_A, TENANT_R);
    }

    @Test
    void aRowThatIsNotActiveIsNotRoutedAndOnceActiveItIs() {
        register();
        jdbc.update("UPDATE common.tenant_schemas SET status = 'PENDING' WHERE tenant_id = ?", TENANT_R);
        registry.refresh();
        assertThat(resolver.knows(TENANT_R)).isFalse();

        jdbc.update("UPDATE common.tenant_schemas SET status = 'ACTIVE' WHERE tenant_id = ?", TENANT_R);
        registry.refresh();
        assertThat(resolver.knows(TENANT_R)).isTrue();
    }

    @Test
    void aPausedTenantIsRefusedItsJobsAndWebhooksStopAndResumingUndoesIt() throws Exception {
        UUID adminId = newAdmin();
        register();
        registry.refresh();
        UserRef admin = new UserRef(adminId, "ADMIN");
        TenantContext.runAs(TENANT_R, () -> appSettings.save(admin, new SaveRequest("3333333333", SECRET_R, "verify-r")));
        String connectUrl = TenantContext.callAs(TENANT_R, () -> exotelSettings.rotateSecret(admin)).connectUrl();
        String exotelSecret = connectUrl.substring(connectUrl.indexOf("?k=") + 3);
        settings.invalidate();
        String token = tokenOf(EMAIL_R);
        byte[] body = "{\"object\":\"whatsapp_business_account\"}".getBytes(StandardCharsets.UTF_8);
        String signature = sign(SECRET_R, body);

        // Running: the right secrets are accepted, so a refusal below is the pause and not a wrong secret
        assertThat(get(token).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verifier.tenantsSigned(body, signature)).containsExactly(TENANT_R);
        assertThat(exotel.allowed(TENANT_R, exotelSecret)).isTrue();
        assertThat(exotel.allowed(TENANT_R, "not-the-secret")).isFalse();
        assertThat(tenantsVisitedByAJob()).contains(TENANT_R);

        // Paused
        jdbc.update("UPDATE common.tenants SET status = 'SUSPENDED', status_note = 'unpaid', status_changed_at = now() WHERE tenant_id = ?", TENANT_R);
        registry.refresh();
        settings.invalidate();
        assertThat(resolver.isSuspended(TENANT_R)).isTrue();
        ResponseEntity<String> paused = get(token);
        assertThat(paused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(paused.getBody()).contains("TENANT_SUSPENDED");
        assertThat(verifier.tenantsSigned(body, signature)).isEmpty();           // WhatsApp: its app secret is not used
        assertThat(exotel.allowed(TENANT_R, exotelSecret)).isFalse();             // Exotel: the right secret is refused too
        assertThat(tenantsVisitedByAJob()).doesNotContain(TENANT_R).contains(TENANT_A);   // its scheduled jobs don't run; the other tenant's do

        // Resumed
        jdbc.update("UPDATE common.tenants SET status = 'ACTIVE', status_note = NULL WHERE tenant_id = ?", TENANT_R);
        registry.refresh();
        settings.invalidate();
        assertThat(get(token).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verifier.tenantsSigned(body, signature)).containsExactly(TENANT_R);
        assertThat(exotel.allowed(TENANT_R, exotelSecret)).isTrue();
        assertThat(tenantsVisitedByAJob()).contains(TENANT_R);
    }

    @Test
    void theFirstTenantFromTheMapCanBePausedToo() {
        String token = tokenOf("admin@test");
        assertThat(get(token).getStatusCode()).isEqualTo(HttpStatus.OK);

        jdbc.update("UPDATE common.tenants SET status = 'SUSPENDED' WHERE tenant_id = ?", TENANT_A);
        registry.refresh();
        ResponseEntity<String> paused = get(token);
        assertThat(paused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(paused.getBody()).contains("TENANT_SUSPENDED");
        assertThat(tenantsVisitedByAJob()).doesNotContain(TENANT_A);

        jdbc.update("UPDATE common.tenants SET status = 'ACTIVE' WHERE tenant_id = ?", TENANT_A);
        registry.refresh();
        assertThat(get(token).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void theDatabaseRefusesARegistryRowThatMsCoreWouldRefuseForEveryTenant() {
        String sql = "INSERT INTO common.tenant_schemas (tenant_id, schema_name, status) VALUES (?, ?, 'ACTIVE')";
        for (String schema : List.of("Bad-Name", "common", "public", "pg_catalog", "1starts_with_digit", "has space", "x".repeat(64))) {
            assertThatThrownBy(() -> jdbc.update(sql, "d0000000-0000-4000-8000-0000000000d4", schema))
                    .as("schema %s", schema).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.update(sql, "D0000000-0000-4000-8000-0000000000D4", "goodschema"))
                .as("upper-case tenant id").isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.tenant_schemas WHERE lower(tenant_id) = 'd0000000-0000-4000-8000-0000000000d4'", Integer.class)).isZero();
    }

    @Test
    void everyTenantHasAPausedOrNotRowAndDeletingTheRegistryRowRemovesIt() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.tenant_schemas s LEFT JOIN common.tenants t USING (tenant_id) WHERE t.tenant_id IS NULL",
                Integer.class)).isZero();

        register();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.tenants WHERE tenant_id = ?", Integer.class, TENANT_R)).isEqualTo(1);
        jdbc.update("DELETE FROM common.tenant_schemas WHERE tenant_id = ?", TENANT_R);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.tenants WHERE tenant_id = ?", Integer.class, TENANT_R)).isZero();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO common.tenants (tenant_id) VALUES (?)", TENANT_R))
                .as("a pause row needs a registry row").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE common.tenants SET status = 'PAUSED' WHERE tenant_id = ?", TENANT_A))
                .as("only ACTIVE and SUSPENDED").isInstanceOf(DataIntegrityViolationException.class);
    }
}
