package com.kvs.crm.sales.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A rep or manager moves a lead to another branch (docs/plans/10-multiple-numbers.md, decision 5), for example when the
 * customer wants another hospital of the trust. The lead and its conversation move ({@link LeadBranch#move}). If the
 * owner doesn't work at the new branch, the lead is routed again inside that branch, or queued there.
 */
@Service
public class LeadMoveService {

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final LeadBranch leadBranch;
    private final RoutingEngine routing;

    public LeadMoveService(JdbcTemplate jdbc, LeadAccess access, LeadBranch leadBranch, RoutingEngine routing) {
        this.jdbc = jdbc;
        this.access = access;
        this.leadBranch = leadBranch;
        this.routing = routing;
    }

    @Transactional
    public void moveToBranch(UserRef caller, UUID dealId, UUID branchId, Instant now) {
        access.requireView(caller, dealId);
        if (branchId == null) {
            throw ApiException.badRequest("branch_required", "Choose the branch to move the lead to.");
        }
        List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, branch_id, assigned_to FROM deals WHERE id = ?", dealId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!"open".equals(rows.get(0).get("status"))) {
            throw ApiException.conflict("lead_closed", "Only an open lead can move to another branch.");
        }
        if (branchId.equals(rows.get(0).get("branch_id"))) {
            throw ApiException.conflict("same_branch", "The lead is already in that branch.");
        }
        Integer active = jdbc.queryForObject("SELECT count(*) FROM branch WHERE id = ? AND active", Integer.class, branchId);
        if (active == null || active == 0) {
            throw ApiException.badRequest("branch_not_found", "That branch doesn't exist, or it is not active.");
        }
        if (!leadBranch.move(dealId, branchId, now)) {
            throw ApiException.conflict("open_lead_in_branch", "The customer already has an open lead in that branch.");
        }
        UUID owner = (UUID) rows.get(0).get("assigned_to");
        boolean ownerStays = owner != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM user_branch WHERE user_id = ? AND branch_id = ?)", Boolean.class, owner, branchId));
        if (!ownerStays) {
            // The new branch's reps take it, by the usual rules; the old owner is left out
            routing.route(dealId, owner == null ? Set.of() : Set.of(owner), "MANUAL", now);
        }
    }
}
