package com.kvs.crm.auth.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Who may see a lead. A rep reaches only their own leads; a manager or admin reaches all. A lead the rep does not own
 * is answered as not found, as the API doc says, so its existence is not revealed.
 */
@Component
public class LeadAccess {

    private final JdbcTemplate jdbc;

    public LeadAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void requireView(UserRef caller, UUID dealId) {
        if (caller.isManager()) {
            return;
        }
        Boolean own = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deals WHERE id = ? AND assigned_to = ?)", Boolean.class, dealId, caller.id());
        if (!Boolean.TRUE.equals(own)) {
            throw ApiException.notFound();
        }
    }

    public void requireManager(UserRef caller) {
        if (!caller.isManager()) {
            throw ApiException.forbidden("managers_only", "Only a manager can do this");
        }
    }

    public void requireAdmin(UserRef caller) {
        if (!caller.isAdmin()) {
            throw ApiException.forbidden("admins_only", "Only an admin can change channel settings");
        }
    }
}
