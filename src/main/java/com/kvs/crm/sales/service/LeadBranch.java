package com.kvs.crm.sales.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The branch a customer's message or call goes to (docs/plans/10-multiple-numbers.md, "Change: numbers belong to the
 * tenant"). The number no longer decides it, because numbers belong to the tenant. In order:
 * <ol>
 *   <li>the branch of the customer's open lead, so a returning customer stays with the branch already handling them;</li>
 *   <li>the tenant's first active branch.</li>
 * </ol>
 * A new lead's branch can then change: when the tenant has 2 or more active branches, the bot asks "Which branch?" and
 * {@link #move} puts the lead there before it is routed.
 */
@Component
public class LeadBranch {

    private final JdbcTemplate jdbc;

    public LeadBranch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public UUID forContact(UUID contactId) {
        List<UUID> open = jdbc.queryForList(
                "SELECT d.branch_id FROM deals d JOIN branch b ON b.id = d.branch_id "
                        + "WHERE d.contact_id = ? AND d.status = 'open' AND b.active ORDER BY d.created_at DESC LIMIT 1",
                UUID.class, contactId);
        if (!open.isEmpty()) {
            return open.get(0);
        }
        return firstBranch();
    }

    /** The tenant's active branches, oldest first: the bot's "Which branch?" list */
    public List<Map<String, Object>> activeBranches() {
        return jdbc.queryForList("SELECT id, name FROM branch WHERE active ORDER BY created_at");
    }

    /**
     * Moves a lead, and its conversation, to another branch (the customer's answer to "Which branch?"). A contact has one
     * conversation per branch: when they already have one in the new branch, the lead's messages move into it and the old
     * one goes. Does nothing when the branch is not active, the lead is already there, or the customer already has another
     * open lead in that branch. The lead keeps its doctor only when the doctor works at the new branch. Returns true when the
     * lead moved.
     */
    @Transactional
    public boolean move(UUID dealId, UUID branchId, Instant now) {
        Integer active = jdbc.queryForObject("SELECT count(*) FROM branch WHERE id = ? AND active", Integer.class, branchId);
        if (active == null || active == 0) {
            return false;
        }
        List<Map<String, Object>> deals = jdbc.queryForList(
                "SELECT contact_id, conversation_id, branch_id, pipeline_id FROM deals WHERE id = ? AND status = 'open'", dealId);
        if (deals.isEmpty()) {
            return false;
        }
        Map<String, Object> deal = deals.get(0);
        UUID contactId = (UUID) deal.get("contact_id");
        UUID conversationId = (UUID) deal.get("conversation_id");
        if (branchId.equals(deal.get("branch_id"))) {
            return false;
        }
        Integer clash = jdbc.queryForObject("SELECT count(*) FROM deals WHERE contact_id = ? AND pipeline_id = ? AND branch_id = ? "
                + "AND status = 'open' AND id <> ?", Integer.class, contactId, deal.get("pipeline_id"), branchId, dealId);
        if (clash != null && clash > 0) {
            return false;
        }
        Timestamp at = Timestamp.from(now);
        if (conversationId != null) {
            List<UUID> there = jdbc.queryForList("SELECT id FROM conversations WHERE contact_id = ? AND branch_id = ?",
                    UUID.class, contactId, branchId);
            if (there.isEmpty()) {
                jdbc.update("UPDATE conversations SET branch_id = ?, updated_at = ? WHERE id = ?", branchId, at, conversationId);
            } else {
                UUID target = there.get(0);
                // Bring the newer state of the old conversation across, then point everything at the one in the new branch
                jdbc.update("UPDATE conversations t SET phone_number_id = COALESCE(s.phone_number_id, t.phone_number_id), "
                        + "last_message_text = s.last_message_text, last_message_at = s.last_message_at, "
                        + "last_inbound_at = GREATEST(s.last_inbound_at, t.last_inbound_at), "
                        + "unread_count = t.unread_count + s.unread_count, updated_at = ? "
                        + "FROM conversations s WHERE t.id = ? AND s.id = ?", at, target, conversationId);
                jdbc.update("UPDATE messages SET conversation_id = ? WHERE conversation_id = ?", target, conversationId);
                jdbc.update("UPDATE deals SET conversation_id = ? WHERE conversation_id = ?", target, conversationId);
                jdbc.update("DELETE FROM conversations WHERE id = ?", conversationId);
            }
        }
        jdbc.update("UPDATE deals SET branch_id = ?, doctor_id = (SELECT d.id FROM doctor d WHERE d.id = deals.doctor_id AND d.branch_id = ?), "
                + "version = version + 1, updated_at = ? WHERE id = ?", branchId, branchId, at, dealId);
        return true;
    }

    /** The tenant's first active branch, or its first branch when none is active. */
    public UUID firstBranch() {
        List<UUID> rows = jdbc.queryForList(
                "SELECT id FROM branch ORDER BY active DESC, created_at LIMIT 1", UUID.class);
        if (rows.isEmpty()) {
            throw new IllegalStateException("The tenant has no branch");
        }
        return rows.get(0);
    }
}
