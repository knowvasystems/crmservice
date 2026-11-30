package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;

/**
 * How long a signed-in user may be idle before the web app signs them out (Settings > Session, admins only). The web app
 * refreshes its token only while the user is within this time, so the sign-out happens on real inactivity.
 */
@Service
public class SessionSettingsService {

    public static final int DEFAULT_IDLE_MINUTES = 30;
    public static final int MIN_IDLE_MINUTES = 5;
    public static final int MAX_IDLE_MINUTES = 480;

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public SessionSettingsService(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /** The idle time now, in minutes. Anyone signed in may read it, so the web app can apply it. */
    public int idleMinutes() {
        List<Integer> rows = jdbc.query("SELECT idle_minutes FROM session_settings WHERE tenant_id = ?",
                (rs, i) -> rs.getInt("idle_minutes"), tenant());
        return rows.isEmpty() ? DEFAULT_IDLE_MINUTES : rows.get(0);
    }

    public int save(UserRef caller, Integer minutes) {
        access.requireAdmin(caller);
        if (minutes == null || minutes < MIN_IDLE_MINUTES || minutes > MAX_IDLE_MINUTES) {
            throw ApiException.badRequest("idle_minutes_out_of_range",
                    "Pick between " + MIN_IDLE_MINUTES + " and " + MAX_IDLE_MINUTES + " minutes");
        }
        jdbc.update("INSERT INTO session_settings (tenant_id, idle_minutes, updated_at, updated_by) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (tenant_id) DO UPDATE SET idle_minutes = EXCLUDED.idle_minutes, "
                        + "updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by",
                tenant(), minutes, Timestamp.from(clock.instant()), caller.id().toString());
        return minutes;
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
