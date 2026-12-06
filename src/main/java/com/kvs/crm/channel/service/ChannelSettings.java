package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.core.tenancy.TenantSchemaResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The channel values the service uses. They come only from Settings, encrypted, and each tenant has its own: the Meta app
 * values (app id, app secret, verify token) and the Exotel URL secret sit in the tenant's channel_secret table, and each
 * WhatsApp number's access token in the tenant's whatsapp_config. A blank value refuses. A tenant's values are cached for 60
 * seconds, and a save clears the cache.
 *
 * <p>The public webhooks run before the tenant is known, so the signature check tries every tenant's app secret
 * ({@link #appSecrets()}) and the Exotel check takes the tenant first ({@link #acceptsExotelSecret}). The methods without a
 * tenant argument ({@link #appState()}, {@link #urlSecretState()}) are for Settings, and read the current tenant's values.
 */
@Slf4j
@Component
public class ChannelSettings {

    static final String WHATSAPP = "WHATSAPP";
    static final String EXOTEL = "EXOTEL";
    static final Duration TTL = Duration.ofSeconds(60);
    /** How long the URL secret from before a rotation keeps working, so Exotel's saved URLs don't break at once */
    public static final Duration ROTATION_GRACE = Duration.ofHours(24);

    /** Where a value comes from and whether it can be read. Never the value itself. */
    public record SecretState(String source, boolean usable, Instant updatedAt, String updatedBy) {
        public boolean set() {
            return source != null;
        }
    }

    public record AppState(String appId, SecretState appSecret, SecretState verifyToken) {
    }

    /** The Exotel URL secret, and until when the one from before the last rotation is still accepted */
    public record UrlSecretState(SecretState current, Instant previousUntil) {
    }

    private record Stored(String value, boolean usable, Instant updatedAt, String updatedBy,
                          String previous, Instant previousUntil) {
    }

    private record Snapshot(Map<String, Stored> rows, Instant loadedAt) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final Clock clock;
    private final TenantSchemaResolver tenants;
    private final String envPublicUrl;
    /** One snapshot per tenant, so a save by one tenant never reads or changes another's */
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    public ChannelSettings(JdbcTemplate jdbc, SecretCipher cipher, Clock clock, TenantSchemaResolver tenants,
                           @Value("${crm.public-url:}") String envPublicUrl) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.clock = clock;
        this.tenants = tenants;
        this.envPublicUrl = envPublicUrl;
    }

    /**
     * The public origin of this service (no path), for the webhook and Exotel URLs: the address the operator saved in
     * common.platform_setting, else CRM_PUBLIC_URL. One for the whole platform; no tenant can change it. Null when neither is
     * set. Read on each call, so a change applies at once.
     */
    public String publicOrigin() {
        List<String> saved = jdbc.queryForList("SELECT value FROM common.platform_setting WHERE name = 'public_url'", String.class);
        String value = saved.isEmpty() ? envPublicUrl : saved.get(0);
        return value == null || value.isBlank() ? null : value.trim().replaceAll("/+$", "");
    }

    /**
     * The usable App Secret of every tenant that has one, by tenant id, for the webhook signature check. A tenant with no
     * secret, or one that cannot be decrypted, is left out, so it refuses everything. Must not be called inside a transaction.
     */
    public Map<String, String> appSecrets() {
        return valuesOfAllTenants("app_secret");
    }

    /** The usable verify token of every tenant that has one, by tenant id, for the webhook handshake. Same rules as {@link #appSecrets()}. */
    public Map<String, String> verifyTokens() {
        return valuesOfAllTenants("verify_token");
    }

    /**
     * True when the presented secret is the tenant's Exotel URL secret, or the one from before its last rotation and still
     * inside its grace period. Compared in constant time. A blank or missing secret, or an unknown tenant, refuses.
     */
    public boolean acceptsExotelSecret(String tenantId, String presented) {
        if (presented == null || presented.isEmpty() || tenantId == null) {
            return false;
        }
        Stored row = snapshot(tenantId).rows().get(key(EXOTEL, "url_secret"));
        if (row == null) {
            return false;
        }
        boolean match = false;
        if (row.usable() && !row.value().isEmpty()) {
            match |= same(row.value(), presented);
        }
        if (row.previous() != null && row.previousUntil() != null && clock.instant().isBefore(row.previousUntil())) {
            match |= same(row.previous(), presented);
        }
        return match;
    }

    /** What the Calls tab may show about the current tenant's URL secret. Never the value. */
    public UrlSecretState urlSecretState() {
        Stored row = snapshot(currentTenant()).rows().get(key(EXOTEL, "url_secret"));
        if (row == null) {
            return new UrlSecretState(new SecretState(null, true, null, null), null);
        }
        Instant until = row.previousUntil() != null && clock.instant().isBefore(row.previousUntil()) ? row.previousUntil() : null;
        return new UrlSecretState(new SecretState("database", row.usable(), row.updatedAt(), row.updatedBy()), until);
    }

    /**
     * The access token of a business number, from this tenant's whatsapp_config. Blank when no number is saved, when no
     * tenant is in context, or when the saved token cannot be read. Read on each send, so a new token applies at once.
     */
    public String accessToken(String phoneNumberId) {
        if (phoneNumberId == null || TenantContext.currentOrNull() == null) {
            return "";
        }
        List<String> saved = jdbc.queryForList(
                "SELECT access_token_enc FROM whatsapp_config WHERE phone_number_id = ?", String.class, phoneNumberId);
        if (saved.isEmpty()) {
            return "";
        }
        try {
            return cipher.decrypt(saved.get(0));
        } catch (RuntimeException e) {
            log.error("The saved access token for a WhatsApp number cannot be decrypted. Check CRM_ENCRYPTION_KEY, then save the number again.");
            return "";
        }
    }

    /** What the settings page may show about the current tenant's app-level values. */
    public AppState appState() {
        Map<String, Stored> rows = snapshot(currentTenant()).rows();
        Stored id = rows.get(key(WHATSAPP, "app_id"));
        String appId = id == null || !id.usable() ? null : id.value();
        return new AppState(appId, state(rows, WHATSAPP, "app_secret"), state(rows, WHATSAPP, "verify_token"));
    }

    /** Clears every tenant's cache. Called after a save commits, so the next request reads the new values. */
    public void invalidate() {
        snapshots.clear();
    }

    private static String key(String provider, String name) {
        return provider + ":" + name;
    }

    private static boolean same(String expected, String given) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private static SecretState state(Map<String, Stored> rows, String provider, String name) {
        Stored row = rows.get(key(provider, name));
        if (row == null) {
            return new SecretState(null, true, null, null);
        }
        return new SecretState("database", row.usable(), row.updatedAt(), row.updatedBy());
    }

    private static String currentTenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    private Map<String, String> valuesOfAllTenants(String name) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String tenantId : tenants.schemas().keySet()) {
            if (tenants.isSuspended(tenantId)) {
                continue;
            }
            try {
                Stored row = snapshot(tenantId).rows().get(key(WHATSAPP, name));
                if (row != null && row.usable() && !row.value().isBlank()) {
                    values.put(tenantId, row.value());
                }
            } catch (RuntimeException e) {
                // One tenant's broken schema must not stop the others' webhooks; that tenant is refused until it is fixed
                log.error("The channel settings of tenant {} cannot be read: {}", tenantId, e.getMessage());
            }
        }
        return values;
    }

    private Snapshot snapshot(String tenantId) {
        String id = tenantId.toLowerCase(); // the tenant registry keeps ids in lower case
        Snapshot s = snapshots.get(id);
        if (s == null || Duration.between(s.loadedAt(), clock.instant()).compareTo(TTL) > 0) {
            s = load(id);
            snapshots.put(id, s);
        }
        return s;
    }

    /** Reads one tenant's channel_secret rows from that tenant's schema */
    private Snapshot load(String tenantId) {
        String active = TenantContext.currentOrNull();
        if (tenantId.equalsIgnoreCase(active)) {
            return read(tenantId);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // A transaction keeps the connection it started with, so it cannot see another tenant's schema
            throw new IllegalStateException("Another tenant's channel settings cannot be read inside a transaction");
        }
        return TenantContext.callAs(tenantId, () -> read(tenantId));
    }

    private Snapshot read(String tenantId) {
        Map<String, Stored> rows = new HashMap<>();
        RowCallbackHandler each = rs -> {
            String provider = rs.getString("provider");
            String name = rs.getString("name");
            String plain;
            boolean usable;
            try {
                plain = cipher.decrypt(rs.getString("value_enc"));
                usable = true;
            } catch (RuntimeException e) {
                log.error("Saved {} setting '{}' of tenant {} cannot be decrypted and is treated as not set. Check CRM_ENCRYPTION_KEY.",
                        provider, name, tenantId);
                plain = "";
                usable = false;
            }
            String previous = null;
            String previousEnc = rs.getString("previous_enc");
            if (previousEnc != null) {
                try {
                    previous = cipher.decrypt(previousEnc);
                } catch (RuntimeException e) {
                    log.error("The previous {} setting '{}' of tenant {} cannot be decrypted and is no longer accepted.", provider, name, tenantId);
                }
            }
            Instant previousUntil = rs.getTimestamp("previous_until") == null ? null : rs.getTimestamp("previous_until").toInstant();
            rows.put(key(provider, name), new Stored(plain, usable, rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("by_name"), previous, previousUntil));
        };
        jdbc.query("SELECT s.provider, s.name, s.value_enc, s.previous_enc, s.previous_until, s.updated_at, u.name AS by_name "
                + "FROM channel_secret s LEFT JOIN common.users u ON u.id = s.updated_by", each);
        return new Snapshot(rows, clock.instant());
    }
}
