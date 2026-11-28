package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Creating reps and setting passwords. Passwords are checked against a minimum length and stored only as BCrypt hashes;
 * no response or log ever carries one.
 */
@Service
public class UserAdminService {

    public static final int MIN_PASSWORD_LENGTH = 10;

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();

    public UserAdminService(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** A rep with a login and a rep profile. Only managers can create reps. */
    @Transactional
    public UUID createRep(UserRef caller, String name, String email, String phone, String password,
                          int maxActiveLeads, int maxNewPerHour, String weight) {
        access.requireManager(caller);
        requireText(name, "name_required", "Name is required");
        requireText(email, "email_required", "Email is required");
        requirePassword(password);
        String tenant = tenant();
        String hash = encoder.encode(password);
        UUID id;
        try {
            id = jdbc.queryForObject(
                    "INSERT INTO common.users (tenant_id, name, email, phone_e164, password_hash, role, active) "
                            + "VALUES (?, ?, ?, ?, ?, 'REP', true) RETURNING id",
                    UUID.class, tenant, name.trim(), email.trim().toLowerCase(), blankToNull(phone), hash);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_user", "A user with this email or phone already exists");
        }
        jdbc.update("INSERT INTO rep_profile (user_id, tenant_id, max_active_leads, max_new_per_hour, weight, status) "
                        + "VALUES (?, ?, ?, ?, ?::numeric, 'OFFLINE')",
                id, tenant, maxActiveLeads, maxNewPerHour, weight == null ? "1.00" : weight);
        return id;
    }

    /** A user changes their own password. The current password must be right. */
    public void changeOwnPassword(UserRef caller, String currentPassword, String newPassword) {
        String hash = jdbc.queryForObject("SELECT password_hash FROM common.users WHERE id = ?", String.class, caller.id());
        if (currentPassword == null || !encoder.matches(currentPassword, hash)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "The current password is not right");
        }
        requirePassword(newPassword);
        jdbc.update("UPDATE common.users SET password_hash = ? WHERE id = ?", encoder.encode(newPassword), caller.id());
    }

    /** A manager sets a new password for a rep, for example after a lost one */
    public void resetPassword(UserRef caller, UUID userId, String newPassword) {
        access.requireManager(caller);
        requirePassword(newPassword);
        int updated = jdbc.update("UPDATE common.users SET password_hash = ? WHERE id = ?", encoder.encode(newPassword), userId);
        if (updated == 0) {
            throw ApiException.notFound();
        }
    }

    static void requirePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw ApiException.badRequest("weak_password",
                    "The password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
    }

    private static void requireText(String value, String code, String message) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(code, message);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
