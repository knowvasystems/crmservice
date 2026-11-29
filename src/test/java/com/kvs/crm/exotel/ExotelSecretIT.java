package com.kvs.crm.exotel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ExotelSettingsService;
import com.kvs.crm.channel.service.ExotelSettingsService.RotatedUrls;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.routing.RoutingFixtures;
import com.kvs.crm.web.ApiException;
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

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The Exotel URL secret and the ExoPhone: admin only, saved encrypted, rotated with a 24-hour grace period, and checked by
 * the webhook over HTTP. Runs against wacrm_test and clears the rows it creates.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "crm.public-url=https://crm.example.test")
@ActiveProfiles("test")
class ExotelSecretIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String EXOPHONE = "+919900000092";
    static final String OTHER_EXOPHONE = "+919900000093";
    static final String BASE = "https://crm.example.test/crmservice/api/v1/public/webhooks/exotel";

    @Autowired TestRestTemplate rest;
    @Autowired ExotelSettingsService exotel;
    @Autowired ChannelSettings settings;
    @Autowired ExotelGuard guard;
    @Autowired SettingsRateLimiter limiter;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired java.time.Clock clock;

    UserRef admin;
    UserRef manager;
    UserRef rep;

    @BeforeEach
    void startClean() {
        jdbc.update("DELETE FROM common.channel_secret WHERE provider = 'EXOTEL'");
        jdbc.update("DELETE FROM acmedata.exotel_config");
        jdbc.update("DELETE FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id IN (?, ?)", EXOPHONE, OTHER_EXOPHONE);
        jdbc.update("DELETE FROM acmedata.settings_audit WHERE area = 'exotel'");
        settings.invalidate();
        limiter.reset();
        admin = userRef("admin@test", "ADMIN");
        manager = userRef("manager@test", "MANAGER");
        rep = new UserRef(RoutingFixtures.RAVI, "REP");
    }

    private UserRef userRef(String email, String role) {
        return new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = ?", UUID.class, email), role);
    }

    private static <T> T inTenant(java.util.function.Supplier<T> action) {
        return TenantContext.callAs(TENANT, action::get);
    }

    /** The secret inside a URL: the part after ?k= */
    private static String secretIn(String url) {
        return url.substring(url.indexOf("?k=") + 3);
    }

    private HttpHeaders bearer(String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(auth.login(email, "Password@123").accessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    @Test
    void onlyAnAdminMayUseTheExotelSettings() {
        assertForbidden(() -> inTenant(() -> exotel.view(manager)));
        assertForbidden(() -> inTenant(() -> exotel.view(rep)));
        assertForbidden(() -> inTenant(() -> exotel.saveExophone(manager, EXOPHONE)));
        assertForbidden(() -> inTenant(() -> exotel.rotateSecret(rep)));
        assertThat(settings.urlSecretState().current().set()).isFalse();
    }

    private static void assertForbidden(Runnable action) {
        ApiException ex = catchThrowableOfType(action::run, ApiException.class);
        assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.code()).isEqualTo("admins_only");
    }

    @Test
    void anExophoneMustBeInternationalAndReplacesTheOldOne() {
        ApiException bad = catchThrowableOfType(() -> inTenant(() -> exotel.saveExophone(admin, "09900000092")), ApiException.class);
        assertThat(bad.code()).isEqualTo("exophone_not_e164");

        inTenant(() -> exotel.saveExophone(admin, EXOPHONE));
        assertThat(inTenant(() -> exotel.view(admin)).exophone()).isEqualTo(EXOPHONE);
        assertThat(jdbc.queryForObject("SELECT tenant_id FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id = ?", String.class, EXOPHONE))
                .isEqualTo(TENANT);

        inTenant(() -> exotel.saveExophone(admin, OTHER_EXOPHONE));
        assertThat(inTenant(() -> exotel.view(admin)).exophone()).isEqualTo(OTHER_EXOPHONE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM common.channel_number WHERE provider = 'EXOTEL' AND external_id = ?", Integer.class, EXOPHONE))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM acmedata.exotel_config", Integer.class)).isOne();
    }

    @Test
    void anExophoneOwnedByAnotherAccountIsRefused() {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id) VALUES ('EXOTEL', ?, 'someone-else')", EXOPHONE);

        ApiException ex = catchThrowableOfType(() -> inTenant(() -> exotel.saveExophone(admin, EXOPHONE)), ApiException.class);

        assertThat(ex.code()).isEqualTo("exophone_owned_elsewhere");
    }

    @Test
    void aRotatedSecretIsAcceptedAndTheWrongOnesAreNot() {
        RotatedUrls first = inTenant(() -> exotel.rotateSecret(admin));
        String secret = secretIn(first.connectUrl());

        assertThat(first.connectUrl()).isEqualTo(BASE + "/connect?k=" + secret);
        assertThat(first.passthruUrl()).isEqualTo(BASE + "/passthru?k=" + secret);
        assertThat(first.previousSecretValidUntil()).as("the first secret has nothing before it").isNull();
        assertThat(guard.allowed(secret)).isTrue();
        assertThat(guard.allowed(secret.substring(1))).isFalse();
        assertThat(guard.allowed("")).isFalse();
        assertThat(guard.allowed(null)).isFalse();
    }

    @Test
    void theSecretFromBeforeARotationWorksForADayThenNot() {
        String before = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());
        RotatedUrls after = inTenant(() -> exotel.rotateSecret(admin));
        String current = secretIn(after.connectUrl());

        Instant until = after.previousSecretValidUntil();
        assertThat(until).isBetween(clock.instant().plus(Duration.ofHours(23)), clock.instant().plus(Duration.ofHours(24).plusSeconds(60)));
        assertThat(guard.allowed(before)).isTrue();
        assertThat(guard.allowed(current)).isTrue();
        assertThat(inTenant(() -> exotel.view(admin)).previousSecretValidUntil()).isNotNull();

        // The grace period is over: the old secret is refused, the new one still works
        jdbc.update("UPDATE common.channel_secret SET previous_until = now() - interval '1 minute' WHERE provider = 'EXOTEL' AND name = 'url_secret'");
        settings.invalidate();
        assertThat(guard.allowed(before)).isFalse();
        assertThat(guard.allowed(current)).isTrue();
    }

    @Test
    void theViewShowsTheBaseAndNeverTheSecret() throws Exception {
        String secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());

        var view = inTenant(() -> exotel.view(admin));

        assertThat(view.baseUrl()).isEqualTo(BASE);
        assertThat(view.secretSet()).isTrue();
        assertThat(view.toString()).doesNotContain(secret);
    }

    @Test
    void theSecretIsNeverLogged() {
        ch.qos.logback.classic.Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        String secret;
        try {
            secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());
            inTenant(() -> exotel.view(admin));
            settings.invalidate();
            guard.allowed(secret);
        } finally {
            root.detachAppender(captured);
        }
        String leaked = secret;
        assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(m -> m.contains(leaked));
    }

    @Test
    void theWebhookAnswersOnlyTheRightSecret() {
        String secret = secretIn(inTenant(() -> exotel.rotateSecret(admin)).connectUrl());

        // An ExoPhone this service does not own: a valid secret gets an empty answer, a wrong one is refused
        ResponseEntity<String> good = rest.getForEntity("/api/v1/public/webhooks/exotel/connect?k=" + secret + "&To=%2B919999999999&CallSid=x", String.class);
        ResponseEntity<String> wrong = rest.getForEntity("/api/v1/public/webhooks/exotel/connect?k=nope&To=%2B919999999999&CallSid=x", String.class);

        assertThat(good.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void theHttpSettingsFollowTheSameRules() {
        ResponseEntity<String> repView = rest.exchange("/api/v1/channel/settings/exotel", HttpMethod.GET,
                new HttpEntity<>(bearer("rep1@test")), String.class);
        assertThat(repView.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        ResponseEntity<String> rotated = rest.exchange("/api/v1/channel/settings/exotel/rotate-secret", HttpMethod.POST,
                new HttpEntity<>(bearer("admin@test")), String.class);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rotated.getBody()).contains("/connect?k=");

        ResponseEntity<String> view = rest.exchange("/api/v1/channel/settings/exotel", HttpMethod.GET,
                new HttpEntity<>(bearer("admin@test")), String.class);
        assertThat(view.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(view.getBody()).contains("\"secretSet\":true").doesNotContain("/connect?k=");
    }
}
