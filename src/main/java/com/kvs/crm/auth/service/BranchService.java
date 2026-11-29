package com.kvs.crm.auth.service;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The tenant's branches (docs/plans/10-multiple-numbers.md): a hospital or location of the tenant. An admin creates and
 * renames them. Everyone sees the branches they work at; an admin sees all of them.
 */
@Service
public class BranchService {

    private static final Pattern CODE = Pattern.compile("^[A-Z0-9_-]{2,20}$");

    public record Branch(String id, String code, String name, String address, boolean active) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final UserAdminService users;

    public BranchService(JdbcTemplate jdbc, LeadAccess access, UserAdminService users) {
        this.jdbc = jdbc;
        this.access = access;
        this.users = users;
    }

    /** The branches the caller works at (an admin: all of them). */
    public List<Branch> list(UserRef caller) {
        Set<UUID> allowed = users.branchesOf(caller);
        String sql = "SELECT id::text AS id, code, name, address, active FROM branch ORDER BY created_at";
        List<Branch> all = jdbc.query(sql, (rs, i) -> new Branch(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                rs.getString("address"), rs.getBoolean("active")));
        if (allowed == null) {
            return all;
        }
        return all.stream().filter(b -> allowed.contains(UUID.fromString(b.id()))).toList();
    }

    public Branch create(UserRef caller, String code, String name, String address) {
        access.requireAdmin(caller);
        String c = code == null ? "" : code.trim().toUpperCase();
        String n = name == null ? "" : name.trim();
        if (!CODE.matcher(c).matches()) {
            throw ApiException.badRequest("branch_code_invalid", "The branch code is 2 to 20 capitals, digits, '-' or '_'.");
        }
        if (n.isEmpty() || n.length() > 120) {
            throw ApiException.badRequest("branch_name_required", "The branch needs a name, up to 120 characters.");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM branch WHERE code = ?", Integer.class, c) > 0) {
            throw ApiException.conflict("branch_code_taken", "Another branch already has this code.");
        }
        String tenant = com.kvs.core.tenancy.TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        UUID id = jdbc.queryForObject("INSERT INTO branch (tenant_id, code, name, address) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, tenant, c, n, blankToNull(address));
        return get(id);
    }

    /** Renames a branch, changes its address, or deactivates it. Its code doesn't change. */
    public Branch update(UserRef caller, UUID id, String name, String address, Boolean active) {
        access.requireAdmin(caller);
        Branch current = get(id);
        String n = name == null ? current.name() : name.trim();
        if (n.isEmpty() || n.length() > 120) {
            throw ApiException.badRequest("branch_name_required", "The branch needs a name, up to 120 characters.");
        }
        jdbc.update("UPDATE branch SET name = ?, address = ?, active = ? WHERE id = ?",
                n, address == null ? current.address() : blankToNull(address), active == null ? current.active() : active, id);
        return get(id);
    }

    private Branch get(UUID id) {
        List<Branch> rows = jdbc.query("SELECT id::text AS id, code, name, address, active FROM branch WHERE id = ?",
                (rs, i) -> new Branch(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                        rs.getString("address"), rs.getBoolean("active")), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
