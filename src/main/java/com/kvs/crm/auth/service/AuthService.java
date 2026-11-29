package com.kvs.crm.auth.service;

import com.kvs.core.service.JwtTokenService;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Sign-in for the CRM: an email and password checked against common.users (BCrypt), and an ms-core token that lasts 30
 * minutes. The token carries the claims ms-core's JwtAuthenticationFilter reads: userId, tenantId and roles.
 * In the platform, authservice takes this over; the token format stays the same.
 */
@Service
public class AuthService {

    public static final Duration TOKEN_TTL = Duration.ofMinutes(30);

    /** Returned to the web app. The token is the bearer for every later call. */
    public record Session(String accessToken, Instant expiresAt, Map<String, Object> user) {
    }

    private final JdbcTemplate jdbc;
    private final JwtTokenService tokens;
    private final LoginLimiter limiter;
    private final Clock clock;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    /** Matches a password against a hash that never matches, so an unknown email takes as long as a wrong password */
    private final String dummyHash = encoder.encode("not-a-real-password");

    public AuthService(JdbcTemplate jdbc, JwtTokenService tokens, LoginLimiter limiter, Clock clock) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.limiter = limiter;
        this.clock = clock;
    }

    private record Account(UUID id, String name, String email, String role, String tenantId, String passwordHash, boolean active,
                           boolean hasPhoto) {
    }

    public Session login(String email, String password) {
        String key = email == null ? "" : email.trim().toLowerCase();
        if (limiter.isLocked(key, clock.instant())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_attempts", "Too many failed sign-ins. Try again in 15 minutes.");
        }
        Account account = accountByEmail(key);
        boolean ok;
        if (account == null) {
            encoder.matches(password == null ? "" : password, dummyHash);
            ok = false;
        } else {
            ok = account.active() && password != null && encoder.matches(password, account.passwordHash());
        }
        if (!ok) {
            limiter.recordFailure(key, clock.instant());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Email or password is not right");
        }
        limiter.clear(key);
        return issue(account);
    }

    /** A fresh token for the signed-in user. The user must still be active. */
    public Session refresh(UserRef caller) {
        Account account = accountById(caller.id());
        if (account == null || !account.active()) {
            throw ApiException.forbidden("invalid_session", "The account is no longer active");
        }
        return issue(account);
    }

    public Map<String, Object> me(UserRef caller) {
        Account account = accountById(caller.id());
        if (account == null) {
            throw ApiException.notFound();
        }
        return profile(account);
    }

    private Session issue(Account account) {
        Instant expires = clock.instant().plus(TOKEN_TTL);
        Map<String, Object> claims = Map.of(
                "userId", account.id().toString(),
                "tenantId", account.tenantId(),
                "roles", List.of("ROLE_" + account.role()));
        String token = tokens.generateToken(account.email(), claims, TOKEN_TTL.toMillis());
        return new Session(token, expires, profile(account));
    }

    private static Map<String, Object> profile(Account account) {
        return Map.of(
                "id", account.id().toString(),
                "name", account.name(),
                "email", account.email(),
                "role", account.role(),
                "tenantId", account.tenantId(),
                "photo", account.hasPhoto());
    }

    private Account accountByEmail(String lowerEmail) {
        List<Account> rows = jdbc.query(
                "SELECT id, name, email, role, tenant_id, password_hash, active, photo_key IS NOT NULL AS has_photo FROM common.users WHERE lower(email) = ?",
                (rs, i) -> readAccount(rs), lowerEmail);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Account accountById(UUID id) {
        List<Account> rows = jdbc.query(
                "SELECT id, name, email, role, tenant_id, password_hash, active, photo_key IS NOT NULL AS has_photo FROM common.users WHERE id = ?",
                (rs, i) -> readAccount(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Account readAccount(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Account(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("email"),
                rs.getString("role"),
                rs.getString("tenant_id"),
                rs.getString("password_hash"),
                rs.getBoolean("active"),
                rs.getBoolean("has_photo"));
    }
}
