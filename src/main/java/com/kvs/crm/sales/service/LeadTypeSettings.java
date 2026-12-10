package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;

/**
 * Whether a lead can be a Buy lead (docs/plans/22-buy-switch.md). A hospital that only books appointments turns Buy off:
 * the lead panel then shows only the Appointment section and the order endpoints are refused. One row in the tenant's
 * own tenant_setting; with no row Buy is on.
 */
@Service
public class LeadTypeSettings {

    static final String BUY_ENABLED = "lead_buy_enabled";

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public LeadTypeSettings(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    /** True unless an admin turned Buy off */
    public boolean buyEnabled() {
        List<String> rows = jdbc.query("SELECT value FROM tenant_setting WHERE name = ?", (rs, i) -> rs.getString(1), BUY_ENABLED);
        return rows.isEmpty() || !"false".equals(rows.get(0));
    }

    /** Refuses an order change while Buy is off */
    public void requireBuy() {
        if (!buyEnabled()) {
            throw ApiException.conflict("buy_off", "Buy leads are turned off for this account.");
        }
    }

    /** Admins only. Returns the value now saved. */
    @Transactional
    public boolean setBuyEnabled(UserRef caller, Boolean on) {
        access.requireAdmin(caller);
        if (on == null) {
            throw ApiException.badRequest("buy_enabled_required", "Say whether Buy leads are on (buyEnabled: true or false).");
        }
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                BUY_ENABLED, String.valueOf(on), caller.id(), Timestamp.from(clock.instant()));
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', ?::text[], 'ok', ?)",
                "sales.lead_types", "{buy_enabled}", caller.id());
        return buyEnabled();
    }
}
