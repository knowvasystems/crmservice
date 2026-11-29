package com.kvs.crm.channel.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings.AppState;
import com.kvs.crm.channel.service.ChannelSettings.SecretState;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads and saves the WhatsApp app-level values (App ID, App Secret, Verify Token) for the admin Settings page. Only an
 * ADMIN may use it. Secrets are written encrypted and are never returned: the view says only whether a value is set,
 * where it came from and who changed it. The audit row names the fields changed, never their values.
 */
@Service
public class WhatsAppAppSettingsService {

    static final String AREA = "whatsapp.app";
    static final String PROVIDER = "WHATSAPP";
    private static final Pattern APP_ID = Pattern.compile("^[0-9]{5,20}$");
    private static final Pattern ORIGIN = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?$");

    /** What the page may show about one secret. */
    public record SecretView(boolean set, String source, boolean usable, Instant updatedAt, String updatedBy) {
    }

    public record AppView(boolean encryptionReady, String appId, SecretView appSecret, SecretView verifyToken) {
    }

    /** What an admin sends. A blank or null field means "keep what is saved". toString never shows the secrets. */
    public record SaveRequest(String appId, String appSecret, String verifyToken) {
        @Override
        public String toString() {
            return "SaveRequest[appId=" + appId + ", appSecret=***, verifyToken=***]";
        }
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ChannelSettings settings;
    private final LeadAccess access;

    public WhatsAppAppSettingsService(JdbcTemplate jdbc, SecretCipher cipher, ChannelSettings settings, LeadAccess access) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.settings = settings;
        this.access = access;
    }

    /** The public origin of this service, as Settings shows it: saved in Settings, else CRM_PUBLIC_URL. */
    public String publicOrigin() {
        return settings.publicOrigin();
    }

    /**
     * Saves the public origin (scheme and host, no path) that the webhook and Exotel URLs are built from. Only https is
     * accepted, because Meta calls the callback over https.
     */
    public String saveCallbackOrigin(UserRef caller, String url) {
        access.requireAdmin(caller);
        String origin = url == null ? "" : url.trim().replaceAll("/+$", "");
        if (origin.isEmpty()) {
            throw ApiException.badRequest("callback_url_required", "Enter the public address, for example https://crm.example.com.");
        }
        if (!ORIGIN.matcher(origin).matches()) {
            throw ApiException.badRequest("callback_url_invalid",
                    "Use the public address only, starting with https, for example https://crm.example.com (no path).");
        }
        jdbc.update("INSERT INTO common.channel_setting (name, value, updated_by, updated_at) VALUES ('public_url', ?, ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                origin, caller.id());
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', '{public_url}', 'ok', ?)",
                "channel.public_url", caller.id());
        return origin;
    }

    public AppView view(UserRef caller) {
        access.requireAdmin(caller);
        return toView(settings.appState());
    }

    @Transactional
    public AppView save(UserRef caller, SaveRequest request) {
        access.requireAdmin(caller);
        String appId = blankToNull(request.appId());
        String appSecret = blankToNull(request.appSecret());
        String verifyToken = blankToNull(request.verifyToken());

        if (appId == null && appSecret == null && verifyToken == null) {
            throw ApiException.badRequest("nothing_to_save", "Enter a value to save");
        }
        if (appId != null && !APP_ID.matcher(appId).matches()) {
            throw ApiException.badRequest("app_id_not_numeric", "The App ID is digits only. Copy it from the Meta app's Basic settings.");
        }
        if (appSecret != null && appSecret.length() < 16) {
            throw ApiException.badRequest("app_secret_too_short", "The App Secret looks too short. Copy it again from Meta.");
        }
        if (verifyToken != null && (verifyToken.length() < 8 || verifyToken.length() > 256)) {
            throw ApiException.badRequest("verify_token_length", "The verify token must be 8 to 256 characters.");
        }
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so settings can't be saved.");
        }

        List<String> changed = new ArrayList<>();
        if (appId != null) {
            store("app_id", appId, caller);
            changed.add("app_id");
        }
        if (appSecret != null) {
            store("app_secret", appSecret, caller);
            changed.add("app_secret");
        }
        if (verifyToken != null) {
            store("verify_token", verifyToken, caller);
            changed.add("verify_token");
        }
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) "
                + "VALUES (?, 'saved', ?::text[], 'ok', ?)", AREA, "{" + String.join(",", changed) + "}", caller.id());

        // Read the new values inside this transaction, and clear the cache again once the commit is done, so no
        // request keeps values read before it.
        settings.invalidate();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                settings.invalidate();
            }
        });
        return toView(settings.appState());
    }

    private void store(String name, String value, UserRef caller) {
        jdbc.update("INSERT INTO common.channel_secret (provider, name, value_enc, updated_by, updated_at) "
                        + "VALUES (?, ?, ?, ?, now()) "
                        + "ON CONFLICT (provider, name) DO UPDATE SET value_enc = EXCLUDED.value_enc, "
                        + "updated_by = EXCLUDED.updated_by, updated_at = now()",
                PROVIDER, name, cipher.encrypt(value), caller.id());
    }

    private AppView toView(AppState state) {
        return new AppView(cipher.ready(), state.appId(), view(state.appSecret()), view(state.verifyToken()));
    }

    private static SecretView view(SecretState state) {
        return new SecretView(state.set(), state.source(), state.usable(), state.updatedAt(), state.updatedBy());
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
