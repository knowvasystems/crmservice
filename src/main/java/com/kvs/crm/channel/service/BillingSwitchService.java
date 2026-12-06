package com.kvs.crm.channel.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * The two switches on the WhatsApp Billing tab (Settings, admins only). They are stored only; nothing reads them yet, so
 * turning one on does not change how messages are sent or alerts are raised. Each tenant keeps its own, one row each in the
 * tenant's schema (table tenant_setting), so one tenant's choice never shows in another's.
 */
@Service
public class BillingSwitchService {

    static final String TEMPLATE_OUTSIDE_WINDOW = "billing_template_outside_window";
    static final String SPEND_ALERT = "billing_spend_alert";

    /** The two switches as Settings shows them. */
    public record Switches(boolean templateOutsideWindow, boolean spendAlert) {
    }

    /** Null means "leave this switch as it is". */
    public record SwitchRequest(Boolean templateOutsideWindow, Boolean spendAlert) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;

    public BillingSwitchService(JdbcTemplate jdbc, LeadAccess access, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
    }

    public Switches view(UserRef caller) {
        access.requireAdmin(caller);
        return new Switches(read(TEMPLATE_OUTSIDE_WINDOW), read(SPEND_ALERT));
    }

    public Switches save(UserRef caller, SwitchRequest request) {
        access.requireAdmin(caller);
        List<String> changed = new ArrayList<>();
        if (request.templateOutsideWindow() != null) {
            store(TEMPLATE_OUTSIDE_WINDOW, request.templateOutsideWindow(), caller);
            changed.add("template_outside_window");
        }
        if (request.spendAlert() != null) {
            store(SPEND_ALERT, request.spendAlert(), caller);
            changed.add("spend_alert");
        }
        if (!changed.isEmpty()) {
            jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', ?::text[], 'ok', ?)",
                    "channel.billing", "{" + String.join(",", changed) + "}", caller.id());
        }
        return view(caller);
    }

    private boolean read(String name) {
        List<String> rows = jdbc.query("SELECT value FROM tenant_setting WHERE name = ?",
                (rs, i) -> rs.getString("value"), name);
        return !rows.isEmpty() && "true".equals(rows.get(0));
    }

    private void store(String name, boolean on, UserRef caller) {
        jdbc.update("INSERT INTO tenant_setting (name, value, updated_by, updated_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                name, String.valueOf(on), caller.id(), Timestamp.from(clock.instant()));
    }
}
