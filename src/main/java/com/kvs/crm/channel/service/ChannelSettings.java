package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The channel values the service uses. They come only from Settings, encrypted: the app-level WhatsApp values and the
 * Exotel URL secret from common.channel_secret, and each WhatsApp number's access token from the tenant's whatsapp_config.
 * A blank value refuses. The shared values are cached for 60 seconds, and a save clears the cache.
 *
 * <p>The shared table is in the common schema, so the public webhooks can read it before the tenant is known.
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
    private final String envPublicUrl;
    private volatile Snapshot snapshot;

    public ChannelSettings(JdbcTemplate jdbc, SecretCipher cipher, Clock clock,
                           @Value("${crm.public-url:}") String envPublicUrl) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.clock = clock;
        this.envPublicUrl = envPublicUrl;
    }

    /**
     * The public origin of this service (no path), for the webhook and Exotel URLs: the address saved in Settings, else
     * CRM_PUBLIC_URL. Null when neither is set. Read on each call, so a change applies at once.
     */
    public String publicOrigin() {
        List<String> saved = jdbc.queryForList("SELECT value FROM common.channel_setting WHERE name = 'public_url'", String.class);
        String value = saved.isEmpty() ? envPublicUrl : saved.get(0);
        return value == null || value.isBlank() ? null : value.trim().replaceAll("/+$", "");
    }

    /** The App Secret for the webhook signature check. Blank means refuse. */
    public String appSecret() {
        return value(WHATSAPP, "app_secret");
    }

    /** The token for the webhook handshake. Blank means refuse. */
    public String verifyToken() {
        return value(WHATSAPP, "verify_token");
    }

    /**
     * True when the presented secret is the Exotel URL secret, or the one from before the last rotation and still inside
     * its grace period. Compared in constant time. Blank or missing means refuse.
     */
    public boolean acceptsExotelSecret(String presented) {
        if (presented == null || presented.isEmpty()) {
            return false;
        }
        Stored row = current().rows().get(key(EXOTEL, "url_secret"));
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

    /** What the Calls tab may show about the URL secret. Never the value. */
    public UrlSecretState urlSecretState() {
        Stored row = current().rows().get(key(EXOTEL, "url_secret"));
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

    /** What the settings page may show about the app-level values. */
    public AppState appState() {
        Stored id = current().rows().get(key(WHATSAPP, "app_id"));
        String appId = id == null || !id.usable() ? null : id.value();
        return new AppState(appId, state(WHATSAPP, "app_secret"), state(WHATSAPP, "verify_token"));
    }

    /** Clears the cache. Called after a save commits, so the next request reads the new values. */
    public void invalidate() {
        snapshot = null;
    }

    private static String key(String provider, String name) {
        return provider + ":" + name;
    }

    private static boolean same(String expected, String given) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private String value(String provider, String name) {
        Stored row = current().rows().get(key(provider, name));
        return row == null || !row.usable() ? "" : row.value();
    }

    private SecretState state(String provider, String name) {
        Stored row = current().rows().get(key(provider, name));
        if (row == null) {
            return new SecretState(null, true, null, null);
        }
        return new SecretState("database", row.usable(), row.updatedAt(), row.updatedBy());
    }

    private Snapshot current() {
        Snapshot s = snapshot;
        if (s == null || Duration.between(s.loadedAt(), clock.instant()).compareTo(TTL) > 0) {
            s = load();
            snapshot = s;
        }
        return s;
    }

    private Snapshot load() {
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
                log.error("Saved {} setting '{}' cannot be decrypted and is treated as not set. Check CRM_ENCRYPTION_KEY.", provider, name);
                plain = "";
                usable = false;
            }
            String previous = null;
            String previousEnc = rs.getString("previous_enc");
            if (previousEnc != null) {
                try {
                    previous = cipher.decrypt(previousEnc);
                } catch (RuntimeException e) {
                    log.error("The previous {} setting '{}' cannot be decrypted and is no longer accepted.", provider, name);
                }
            }
            Instant previousUntil = rs.getTimestamp("previous_until") == null ? null : rs.getTimestamp("previous_until").toInstant();
            rows.put(key(provider, name), new Stored(plain, usable, rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("by_name"), previous, previousUntil));
        };
        jdbc.query("SELECT s.provider, s.name, s.value_enc, s.previous_enc, s.previous_until, s.updated_at, u.name AS by_name "
                + "FROM common.channel_secret s LEFT JOIN common.users u ON u.id = s.updated_by", each);
        return new Snapshot(rows, clock.instant());
    }
}
