package com.kvs.crm.channel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.SignatureVerifier;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.RAVI;
import static com.kvs.crm.routing.RoutingFixtures.TENANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The WhatsApp app-level settings: saved values only (no environment fallback), only an admin may change them, nothing secret
 * is returned or logged, and the webhook uses the saved values at once. Uses the test profile's wacrm_test database, and
 * clears the channel_secret rows before and after each test, so each test starts with nothing saved.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WhatsAppSettingsIT {

    static final String SENTINEL_SECRET = "sentinel-app-secret-7f3a9c1e";
    static final String SENTINEL_TOKEN = "sentinel-verify-token-5b2d8e0f";
    static final String ADMIN_EMAIL = "admin@test";
    static final String REP_EMAIL = "rep1@test";
    static final String PASSWORD = "Password@123";

    @Autowired TestRestTemplate rest;
    @Autowired WhatsAppAppSettingsService service;
    @Autowired ChannelSettings settings;
    @Autowired SignatureVerifier verifier;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    UserRef admin;
    UserRef manager;
    UserRef rep;

    @BeforeEach
    void startFromTheEnvironmentOnly() {
        clearSettings();
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, ADMIN_EMAIL), "ADMIN");
        manager = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'manager@test'", UUID.class), "MANAGER");
        rep = new UserRef(RAVI, "REP");
    }

    @AfterEach
    void leaveNothingSaved() {
        clearSettings();
    }

    private void clearSettings() {
        jdbc.update("DELETE FROM acmedata.channel_secret WHERE provider = 'WHATSAPP'");
        jdbc.update("DELETE FROM common.platform_setting WHERE name = 'public_url'");
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'whatsapp.app'");
        settings.invalidate();
    }

    /** What Settings shows of the test tenant's app values */
    private ChannelSettings.AppState appState() {
        return TenantContext.callAs(TENANT, settings::appState);
    }

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void nothingSavedRefusesEverything() throws Exception {
        assertThat(settings.appSecrets()).isEmpty();
        assertThat(settings.verifyTokens()).isEmpty();
        assertThat(appState().appSecret().set()).isFalse();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.tenantsSigned(body, sign("test-app-secret", body))).isEmpty();
        assertThat(verifier.verifyTokenMatches("test-verify-token")).isFalse();
    }

    @Test
    void aSavedValueWinsAndTakesEffectAtOnce() throws Exception {
        save(admin, new SaveRequest("1234567890", SENTINEL_SECRET, SENTINEL_TOKEN));

        assertThat(settings.appSecrets()).containsEntry(TENANT, SENTINEL_SECRET);
        assertThat(verifier.verifyTokenMatches(SENTINEL_TOKEN)).isTrue();
        assertThat(verifier.verifyTokenMatches("test-verify-token")).isFalse();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.tenantsSigned(body, sign(SENTINEL_SECRET, body))).containsExactly(TENANT);
        assertThat(appState().appSecret().source()).isEqualTo("database");
        assertThat(appState().appId()).isEqualTo("1234567890");
    }

    @Test
    void aBlankFieldKeepsTheSavedValue() {
        save(admin, new SaveRequest(null, SENTINEL_SECRET, null));
        save(admin, new SaveRequest("", null, "another-token-123"));

        assertThat(settings.appSecrets()).containsEntry(TENANT, SENTINEL_SECRET);
        assertThat(settings.verifyTokens()).containsEntry(TENANT, "another-token-123");
    }

    @Test
    void aSavedValueThatCannotBeDecryptedRefusesEverything() throws Exception {
        jdbc.update("INSERT INTO acmedata.channel_secret (provider, name, value_enc, updated_by) VALUES ('WHATSAPP', 'app_secret', 'v1:AAAA:BBBB', ?)",
                admin.id());
        settings.invalidate();

        assertThat(settings.appSecrets()).doesNotContainKey(TENANT);
        assertThat(appState().appSecret().usable()).isFalse();
        // An unreadable saved value is not replaced by anything else: the signature is refused
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.tenantsSigned(body, sign("test-app-secret", body))).isEmpty();
    }

    @Test
    void onlyAnAdminMayViewOrChange() {
        assertThatThrownBy(() -> view(rep)).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> view(manager)).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("admins_only"));
        assertThatThrownBy(() -> save(manager, new SaveRequest(null, SENTINEL_SECRET, null)))
                .isInstanceOf(ApiException.class);
        assertThat(appState().appSecret().set()).isFalse(); // nothing was saved
    }

    @Test
    void theViewNeverContainsASecretValue() throws Exception {
        save(admin, new SaveRequest("1234567890", SENTINEL_SECRET, SENTINEL_TOKEN));

        String view = json.writeValueAsString(view(admin));
        assertThat(view).doesNotContain(SENTINEL_SECRET, SENTINEL_TOKEN);
        assertThat(view).contains("\"source\":\"database\"", "\"updatedBy\"", "\"encryptionReady\":true");
    }

    @Test
    void badValuesAreRefusedWithAClearCode() {
        assertCode(() -> save(admin, new SaveRequest("12ab", null, null)), "app_id_not_numeric");
        assertCode(() -> save(admin, new SaveRequest(null, "short", null)), "app_secret_too_short");
        assertCode(() -> save(admin, new SaveRequest(null, null, "abc")), "verify_token_length");
        assertCode(() -> save(admin, new SaveRequest("  ", "", null)), "nothing_to_save");
        assertThat(appState().appSecret().set()).isFalse(); // nothing was saved
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(code));
    }

    @Test
    void aSaveWritesAnAuditRowWithFieldNamesOnly() {
        save(admin, new SaveRequest("1234567890", SENTINEL_SECRET, SENTINEL_TOKEN));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT array_to_string(fields, ',') AS fields, outcome, changed_by, row(area, action, fields, outcome)::text AS whole "
                        + "FROM acmedata.settings_audit WHERE area = 'whatsapp.app' ORDER BY id DESC LIMIT 1");
        assertThat(row.get("fields")).isEqualTo("app_id,app_secret,verify_token");
        assertThat(row.get("outcome")).isEqualTo("ok");
        assertThat(row.get("changed_by")).isEqualTo(admin.id());
        assertThat((String) row.get("whole")).doesNotContain(SENTINEL_SECRET, SENTINEL_TOKEN);
    }

    @Test
    void secretsNeverReachTheLogs() {
        ch.qos.logback.classic.Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        try {
            save(admin, new SaveRequest("1234567890", SENTINEL_SECRET, SENTINEL_TOKEN));
            view(admin);
            settings.invalidate();
            settings.appSecrets();
        } finally {
            root.detachAppender(captured);
        }
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(SENTINEL_SECRET) || m.contains(SENTINEL_TOKEN));
    }

    private WhatsAppAppSettingsService.AppView save(UserRef who, SaveRequest request) {
        return TenantContext.callAs(TENANT, () -> service.save(who, request));
    }

    private WhatsAppAppSettingsService.AppView view(UserRef who) {
        return TenantContext.callAs(TENANT, () -> service.view(who));
    }

    private HttpHeaders bearer(String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, PASSWORD).accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    @Test
    void theAdminSavesAndReadsOverHttp() throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("appId", "1234567890");
        body.put("appSecret", SENTINEL_SECRET);
        body.put("verifyToken", SENTINEL_TOKEN);

        ResponseEntity<String> saved = rest.exchange("/api/v1/channel/settings/whatsapp/app", HttpMethod.PUT,
                new HttpEntity<>(json.writeValueAsString(body), bearer(ADMIN_EMAIL)), String.class);
        assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).doesNotContain(SENTINEL_SECRET, SENTINEL_TOKEN);

        ResponseEntity<String> read = rest.exchange("/api/v1/channel/settings/whatsapp/app", HttpMethod.GET,
                new HttpEntity<>(bearer(ADMIN_EMAIL)), String.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).doesNotContain(SENTINEL_SECRET, SENTINEL_TOKEN);
    }

    @Test
    void aRepIsForbiddenAndAnAnonymousCallerIsUnauthorised() {
        ResponseEntity<String> asRep = rest.exchange("/api/v1/channel/settings/whatsapp/app", HttpMethod.GET,
                new HttpEntity<>(bearer(REP_EMAIL)), String.class);
        assertThat(asRep.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> anonymous = rest.getForEntity("/api/v1/channel/settings/whatsapp/app", String.class);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void theWebhookHandshakeFollowsTheSavedToken() {
        save(admin, new SaveRequest(null, null, SENTINEL_TOKEN));

        ResponseEntity<String> saved = rest.getForEntity(
                "/api/v1/public/webhooks/whatsapp?hub.mode=subscribe&hub.verify_token=" + SENTINEL_TOKEN + "&hub.challenge=4242",
                String.class);
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody()).isEqualTo("4242");

        ResponseEntity<String> old = rest.getForEntity(
                "/api/v1/public/webhooks/whatsapp?hub.mode=subscribe&hub.verify_token=test-verify-token&hub.challenge=4242",
                String.class);
        assertThat(old.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void thePublicAddressIsThePlatformsAndNoTenantAdminCanChangeIt() {
        // What the service uses when the operator has saved nothing (CRM_PUBLIC_URL, or none)
        String fromEnvironment = TenantContext.callAs(TENANT, () -> service.publicOrigin());

        // The operator's address wins over the variable; a trailing slash is dropped
        jdbc.update("INSERT INTO common.platform_setting (name, value) VALUES ('public_url', 'https://operator-host.example.test/') "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value");
        assertThat(TenantContext.callAs(TENANT, () -> service.publicOrigin())).isEqualTo("https://operator-host.example.test");
        assertThat(settings.publicOrigin()).isEqualTo("https://operator-host.example.test");

        // A tenant admin has no way to change it: the endpoint is gone, and the value stays
        ResponseEntity<String> attempt = rest.exchange("/api/v1/channel/settings/whatsapp/public-url", HttpMethod.PUT,
                new HttpEntity<>("{\"url\":\"https://tenant-admin.example.test\"}", bearer(ADMIN_EMAIL)), String.class);
        assertThat(attempt.getStatusCode().is2xxSuccessful()).as(attempt.getBody()).isFalse();
        assertThat(TenantContext.callAs(TENANT, () -> service.publicOrigin())).isEqualTo("https://operator-host.example.test");

        // The Settings overview still shows the address, built from it
        ResponseEntity<String> overview = rest.exchange("/api/v1/channel/settings/whatsapp", HttpMethod.GET,
                new HttpEntity<>(bearer(ADMIN_EMAIL)), String.class);
        assertThat(overview.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overview.getBody()).contains("https://operator-host.example.test/crmservice/api/v1/public/webhooks/whatsapp");

        // Removing the operator's row falls back to the environment again
        jdbc.update("DELETE FROM common.platform_setting WHERE name = 'public_url'");
        assertThat(TenantContext.callAs(TENANT, () -> service.publicOrigin())).isEqualTo(fromEnvironment);
    }
}
