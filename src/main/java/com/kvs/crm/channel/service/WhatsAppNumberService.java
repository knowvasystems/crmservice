package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MetaGraph.NumberInfo;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * This tenant's WhatsApp business number: save it (checked with Meta first), test it, or reset it. One number per tenant
 * for now. The access token is stored encrypted and never returned. Managers may read the status, which holds no secret.
 */
@Service
public class WhatsAppNumberService {

    static final String PROVIDER = "WHATSAPP";
    static final String AREA = "whatsapp.number";
    private static final Pattern DIGITS = Pattern.compile("^[0-9]{5,20}$");
    private static final Pattern PIN = Pattern.compile("^[0-9]{6}$");

    /** What an admin sends. toString never shows the token or the PIN. */
    public record NumberRequest(String phoneNumberId, String wabaId, String accessToken, String pin) {
        @Override
        public String toString() {
            return "NumberRequest[phoneNumberId=" + phoneNumberId + ", wabaId=" + wabaId + ", accessToken=***, pin=***]";
        }
    }

    /** What the admin page shows. No token, only whether one is saved. */
    public record NumberView(String phoneNumberId, String wabaId, boolean accessTokenSet, String displayPhone,
                             String verifiedName, Instant registeredAt, Instant subscribedAppsAt, Instant lastCheckAt,
                             Boolean lastCheckOk, MetaError lastError, Instant updatedAt, String updatedBy) {
    }

    /** What managers see: whether the number works and when Meta last sent us something. No ids and no tokens. */
    public record StatusView(boolean connected, String displayPhone, String verifiedName, boolean registered,
                             boolean subscribed, Instant lastCheckAt, Boolean lastCheckOk, String lastErrorMessage,
                             Instant lastEventAt) {
    }

    private record Row(String phoneNumberId, String wabaId, String accessTokenEnc, String displayPhone,
                       String verifiedName, Instant registeredAt, Instant subscribedAt, Instant lastCheckAt,
                       Boolean lastCheckOk, MetaError lastError, Instant updatedAt, String updatedBy) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ChannelSettings settings;
    private final MetaGraph graph;
    private final LeadAccess access;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public WhatsAppNumberService(JdbcTemplate jdbc, SecretCipher cipher, ChannelSettings settings, MetaGraph graph,
                                 LeadAccess access, TransactionTemplate tx, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.settings = settings;
        this.graph = graph;
        this.access = access;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /**
     * Checks the number with Meta, then saves it. The token must work for the number, and the number must belong to the
     * WhatsApp Business Account given. A failed registration or subscription still saves the number, and the page shows
     * what failed. A failed check saves nothing.
     */
    public NumberView save(UserRef caller, NumberRequest request) {
        access.requireAdmin(caller);
        String pnid = trimToNull(request.phoneNumberId());
        String waba = trimToNull(request.wabaId());
        String token = trimToNull(request.accessToken());
        String pin = trimToNull(request.pin());
        if (pnid == null || !DIGITS.matcher(pnid).matches()) {
            throw ApiException.badRequest("phone_number_id_not_numeric", "The Phone Number ID is digits only. Copy it from Meta, WhatsApp, API Setup.");
        }
        if (waba == null || !DIGITS.matcher(waba).matches()) {
            throw ApiException.badRequest("waba_id_not_numeric", "The WhatsApp Business Account ID is digits only.");
        }
        if (token == null || token.length() < 20) {
            throw ApiException.badRequest("access_token_required", "Paste the permanent access token. It is checked with Meta before it is saved.");
        }
        if (pin != null && !PIN.matcher(pin).matches()) {
            throw ApiException.badRequest("pin_not_six_digits", "The two-step PIN is six digits. Leave it blank if the number has none.");
        }
        requireCipher();
        String tenant = tenant();
        String owner = ownerOf(pnid);
        if (owner != null && !owner.equals(tenant)) {
            throw ApiException.conflict("number_owned_elsewhere", "This number is already connected to another account.");
        }

        // 1. The token must work for this number.
        NumberInfo info = graph.number("verify_number", token, pnid);
        // 2. The number must belong to the WhatsApp Business Account the admin gave.
        Set<String> wabaNumbers = graph.wabaNumberIds("waba_phone_numbers", token, waba);
        if (!wabaNumbers.contains(pnid)) {
            throw ApiException.badRequest("number_not_in_waba", "This number is not in that WhatsApp Business Account. Check both IDs.");
        }

        Instant now = clock.instant();
        Optional<Row> previous = currentRow();
        Instant registeredAt = previous.filter(p -> pnid.equals(p.phoneNumberId())).map(Row::registeredAt).orElse(null);
        MetaError failure = null;
        List<String> fields = new ArrayList<>(List.of("phone_number_id", "waba_id", "access_token"));

        // 3. Registration needs the two-step PIN, which is used once and never stored (as in crm_webapp).
        if (pin != null) {
            fields.add("registration");
            try {
                graph.register("register", token, pnid, pin);
                registeredAt = now;
            } catch (MetaCallException e) {
                failure = e.error();
            }
        }
        // 4. Subscribe the account to our app, so Meta sends this number's messages to us.
        Instant subscribedAt = null;
        try {
            graph.subscribe("subscribed_apps", token, waba);
            subscribedAt = now;
        } catch (MetaCallException e) {
            if (failure == null) {
                failure = e.error();
            }
        }

        // 5. Save everything in one transaction, after the Meta calls.
        final MetaError saved = failure;
        final Instant registered = registeredAt;
        final Instant subscribed = subscribedAt;
        final String encrypted = cipher.encrypt(token);
        tx.executeWithoutResult(status -> {
            for (String old : jdbc.queryForList("SELECT phone_number_id FROM whatsapp_config WHERE phone_number_id <> ?", String.class, pnid)) {
                jdbc.update("DELETE FROM whatsapp_config WHERE phone_number_id = ?", old);
                releaseNumber(old, tenant);
            }
            jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT (provider, external_id) DO UPDATE SET label = EXCLUDED.label", PROVIDER, pnid, tenant, info.verifiedName());
            jdbc.update("INSERT INTO whatsapp_config (phone_number_id, waba_id, access_token_enc, display_phone, verified_name, "
                            + "registered_at, subscribed_apps_at, last_check_at, last_check_ok, last_error, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?) "
                            + "ON CONFLICT (phone_number_id) DO UPDATE SET waba_id = EXCLUDED.waba_id, "
                            + "access_token_enc = EXCLUDED.access_token_enc, display_phone = EXCLUDED.display_phone, "
                            + "verified_name = EXCLUDED.verified_name, registered_at = EXCLUDED.registered_at, "
                            + "subscribed_apps_at = EXCLUDED.subscribed_apps_at, last_check_at = EXCLUDED.last_check_at, "
                            + "last_check_ok = EXCLUDED.last_check_ok, last_error = EXCLUDED.last_error, "
                            + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                    pnid, waba, encrypted, info.displayPhone(), info.verifiedName(), ts(registered), ts(subscribed),
                    ts(now), saved == null, errorJson(saved), caller.id(), ts(now));
            audit(caller, "saved", fields, saved == null ? "ok" : "saved_with_meta_error");
        });
        return view(currentRow().orElseThrow());
    }

    /** Re-checks the saved number and its subscription with Meta, and records the result. */
    public NumberView test(UserRef caller) {
        access.requireAdmin(caller);
        Row row = currentRow().orElseThrow(() -> ApiException.badRequest("no_number", "No WhatsApp number is connected yet."));
        String token = readToken(row);
        MetaError error = null;
        NumberInfo info = null;
        try {
            info = graph.number("verify_number", token, row.phoneNumberId());
        } catch (MetaCallException e) {
            error = e.error();
        }
        String appId = settings.appState().appId();
        if (error == null && appId != null) {
            try {
                if (!graph.subscribedAppIds("subscription", token, row.wabaId()).contains(appId)) {
                    error = new MetaError("subscription", null, null, null,
                            "Meta does not send this number's messages to our app. Save the number again to subscribe it.");
                }
            } catch (MetaCallException e) {
                error = e.error();
            }
        }
        final MetaError result = error;
        final NumberInfo found = info;
        Instant now = clock.instant();
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE whatsapp_config SET last_check_at = ?, last_check_ok = ?, last_error = CAST(? AS jsonb), "
                            + "display_phone = COALESCE(?, display_phone), verified_name = COALESCE(?, verified_name) "
                            + "WHERE phone_number_id = ?",
                    ts(now), result == null, errorJson(result), found == null ? null : found.displayPhone(),
                    found == null ? null : found.verifiedName(), row.phoneNumberId());
            audit(caller, "tested", List.of(), result == null ? "ok" : "meta_error");
        });
        return view(currentRow().orElseThrow());
    }

    /** Removes this tenant's number. Messages from it stop arriving here. */
    public void reset(UserRef caller) {
        access.requireAdmin(caller);
        String tenant = tenant();
        tx.executeWithoutResult(status -> {
            for (String old : jdbc.queryForList("SELECT phone_number_id FROM whatsapp_config", String.class)) {
                releaseNumber(old, tenant);
            }
            jdbc.update("DELETE FROM whatsapp_config");
            audit(caller, "reset", List.of(), "ok");
        });
    }

    /** The admin's view of the number, or null when none is saved. */
    public NumberView view(UserRef caller) {
        access.requireAdmin(caller);
        return currentRow().map(this::view).orElse(null);
    }

    /** The manager's view: no ids and no tokens. */
    public StatusView status(UserRef caller) {
        access.requireManager(caller);
        Instant lastEvent = lastEventAt();
        Optional<Row> row = currentRow();
        if (row.isEmpty()) {
            return new StatusView(false, null, null, false, false, null, null, null, lastEvent);
        }
        Row r = row.get();
        return new StatusView(Boolean.TRUE.equals(r.lastCheckOk()), r.displayPhone(), r.verifiedName(),
                r.registeredAt() != null, r.subscribedAt() != null, r.lastCheckAt(), r.lastCheckOk(),
                r.lastError() == null ? null : r.lastError().message(), lastEvent);
    }

    /** When Meta last sent this tenant a WhatsApp event. Called only after an admin or manager check. */
    public Instant lastEventAt() {
        Timestamp last = jdbc.queryForObject("SELECT max(received_at) FROM webhook_event WHERE source = 'WHATSAPP'", Timestamp.class);
        return last == null ? null : last.toInstant();
    }

    private Optional<Row> currentRow() {
        return jdbc.query("SELECT c.phone_number_id, c.waba_id, c.access_token_enc, c.display_phone, c.verified_name, "
                        + "c.registered_at, c.subscribed_apps_at, c.last_check_at, c.last_check_ok, c.last_error::text AS last_error, "
                        + "c.updated_at, u.name AS updated_by "
                        + "FROM whatsapp_config c LEFT JOIN common.users u ON u.id = c.updated_by "
                        + "ORDER BY c.updated_at DESC LIMIT 1",
                (rs, i) -> row(rs)).stream().findFirst();
    }

    private Row row(ResultSet rs) throws SQLException {
        String error = rs.getString("last_error");
        return new Row(rs.getString("phone_number_id"), rs.getString("waba_id"), rs.getString("access_token_enc"),
                rs.getString("display_phone"), rs.getString("verified_name"),
                instant(rs, "registered_at"), instant(rs, "subscribed_apps_at"), instant(rs, "last_check_at"),
                (Boolean) rs.getObject("last_check_ok"), error == null ? null : parseError(error),
                instant(rs, "updated_at"), rs.getString("updated_by"));
    }

    private NumberView view(Row r) {
        return new NumberView(r.phoneNumberId(), r.wabaId(), r.accessTokenEnc() != null, r.displayPhone(), r.verifiedName(),
                r.registeredAt(), r.subscribedAt(), r.lastCheckAt(), r.lastCheckOk(), r.lastError(), r.updatedAt(), r.updatedBy());
    }

    private String readToken(Row row) {
        try {
            return cipher.decrypt(row.accessTokenEnc());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("access_token_unreadable",
                    "The saved access token can't be read. Check CRM_ENCRYPTION_KEY, then save the number again.");
        }
    }

    private String ownerOf(String phoneNumberId) {
        List<String> owners = jdbc.queryForList(
                "SELECT tenant_id FROM common.channel_number WHERE provider = ? AND external_id = ?", String.class, PROVIDER, phoneNumberId);
        return owners.isEmpty() ? null : owners.get(0);
    }

    private void releaseNumber(String phoneNumberId, String tenant) {
        jdbc.update("DELETE FROM common.channel_number WHERE provider = ? AND external_id = ? AND tenant_id = ?",
                PROVIDER, phoneNumberId, tenant);
    }

    private void audit(UserRef caller, String action, List<String> fields, String outcome) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], ?, ?)",
                AREA, action, "{" + String.join(",", fields) + "}", outcome, caller.id());
    }

    private void requireCipher() {
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so the number can't be saved.");
        }
    }

    private String errorJson(MetaError error) {
        if (error == null) {
            return null;
        }
        try {
            return json.writeValueAsString(error);
        } catch (Exception e) {
            return null;
        }
    }

    private MetaError parseError(String text) {
        try {
            return json.readValue(text, MetaError.class);
        } catch (Exception e) {
            return new MetaError("unknown", null, null, null, "The last check failed, and its details could not be read.");
        }
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
