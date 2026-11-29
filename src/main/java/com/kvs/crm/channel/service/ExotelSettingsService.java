package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings.UrlSecretState;
import com.kvs.crm.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The Exotel side of Settings: this tenant's ExoPhone, and the shared URL secret that Exotel sends back in the ?k= of its
 * two URLs. Rotating makes a new secret; the one before it keeps working for 24 hours, so the URLs saved in Exotel don't
 * break at once. Only an admin may use it. The secret is never logged, and it is returned only by a rotation, once.
 */
@Service
public class ExotelSettingsService {

    static final String AREA = "exotel";
    static final String PROVIDER = "EXOTEL";
    private static final Pattern EXOPHONE = Pattern.compile("^\\+[0-9]{8,15}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What the Calls tab shows. baseUrl is null until CRM_PUBLIC_URL is set; the URLs are built from it. */
    public record ExotelView(boolean encryptionReady, String exophone, String baseUrl, boolean secretSet,
                             Instant secretUpdatedAt, String secretUpdatedBy, Instant previousSecretValidUntil) {
    }

    /** The two URLs with the secret, returned once by a rotation */
    public record RotatedUrls(String connectUrl, String passthruUrl, Instant previousSecretValidUntil) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ChannelSettings settings;
    private final LeadAccess access;
    private final TransactionTemplate tx;
    private final Clock clock;
    
    private final String contextPath;

    public ExotelSettingsService(JdbcTemplate jdbc, SecretCipher cipher, ChannelSettings settings, LeadAccess access,
                                 TransactionTemplate tx, Clock clock,
                                 
                                 @Value("${server.servlet.context-path:}") String contextPath) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.settings = settings;
        this.access = access;
        this.tx = tx;
        this.clock = clock;
        
        this.contextPath = contextPath == null ? "" : contextPath;
    }

    public ExotelView view(UserRef caller) {
        access.requireAdmin(caller);
        List<String> numbers = jdbc.queryForList("SELECT exophone FROM exotel_config ORDER BY updated_at DESC LIMIT 1", String.class);
        UrlSecretState state = settings.urlSecretState();
        return new ExotelView(cipher.ready(), numbers.isEmpty() ? null : numbers.get(0), baseUrl(), state.current().set(),
                state.current().updatedAt(), state.current().updatedBy(), state.previousUntil());
    }

    /** Saves this tenant's ExoPhone. It is also the number the Exotel webhooks use to find the tenant. */
    public ExotelView saveExophone(UserRef caller, String exophone) {
        access.requireAdmin(caller);
        String number = exophone == null ? "" : exophone.trim();
        if (!EXOPHONE.matcher(number).matches()) {
            throw ApiException.badRequest("exophone_not_e164", "The ExoPhone is in international form, for example +919900000091.");
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        List<String> owners = jdbc.queryForList(
                "SELECT tenant_id FROM common.channel_number WHERE provider = ? AND external_id = ?", String.class, PROVIDER, number);
        if (!owners.isEmpty() && !owners.get(0).equals(tenant)) {
            throw ApiException.conflict("exophone_owned_elsewhere", "This ExoPhone is already connected to another account.");
        }
        tx.executeWithoutResult(status -> {
            for (String old : jdbc.queryForList("SELECT exophone FROM exotel_config", String.class)) {
                jdbc.update("DELETE FROM common.channel_number WHERE provider = ? AND external_id = ? AND tenant_id = ?", PROVIDER, old, tenant);
            }
            jdbc.update("DELETE FROM exotel_config");
            jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES (?, ?, ?, 'ExoPhone') "
                    + "ON CONFLICT (provider, external_id) DO UPDATE SET label = EXCLUDED.label", PROVIDER, number, tenant);
            jdbc.update("INSERT INTO exotel_config (exophone, updated_by, updated_at) VALUES (?, ?, now())", number, caller.id());
            audit(caller, "exophone_saved", "{exophone}");
        });
        return view(caller);
    }

    /**
     * Makes a new URL secret and returns the two URLs with it, once. The previous secret keeps working for 24 hours.
     * Needs the encryption key and CRM_PUBLIC_URL, because the URLs are built from the public address.
     */
    public RotatedUrls rotateSecret(UserRef caller) {
        access.requireAdmin(caller);
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so the secret can't be saved.");
        }
        String base = baseUrl();
        if (base == null) {
            throw ApiException.conflict("public_url_not_set", "Set CRM_PUBLIC_URL on the server first. The URLs are built from it.");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String encrypted = cipher.encrypt(secret);
        Instant now = clock.instant();
        Instant previousUntil = now.plus(ChannelSettings.ROTATION_GRACE);
        boolean hadSecret = !jdbc.queryForList(
                "SELECT value_enc FROM common.channel_secret WHERE provider = ? AND name = 'url_secret'", String.class, PROVIDER).isEmpty();
        tx.executeWithoutResult(status -> {
            // The row being replaced becomes the previous secret, with its end time
            jdbc.update("INSERT INTO common.channel_secret (provider, name, value_enc, previous_enc, previous_until, updated_by, updated_at) "
                            + "VALUES (?, 'url_secret', ?, NULL, NULL, ?, ?) "
                            + "ON CONFLICT (provider, name) DO UPDATE SET previous_enc = common.channel_secret.value_enc, "
                            + "previous_until = ?, value_enc = EXCLUDED.value_enc, "
                            + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                    PROVIDER, encrypted, caller.id(), Timestamp.from(now), Timestamp.from(previousUntil));
            audit(caller, "secret_rotated", "{url_secret}");
        });
        // The transaction has committed by now, so the next read sees the new secret
        settings.invalidate();
        return new RotatedUrls(
                base + "/connect?k=" + secret,
                base + "/passthru?k=" + secret,
                hadSecret ? previousUntil : null);
    }

    /** The public base of the Exotel URLs, or null when CRM_PUBLIC_URL is not set */
    String baseUrl() {
        String origin = settings.publicOrigin();
        if (origin == null) {
            return null;
        }
        return origin + contextPath + "/api/v1/public/webhooks/exotel";
    }

    private void audit(UserRef caller, String action, String fields) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, action, fields, caller.id());
    }
}
