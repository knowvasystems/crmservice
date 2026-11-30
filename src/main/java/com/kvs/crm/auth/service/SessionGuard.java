package com.kvs.crm.auth.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Runs after ms-core's JWT filter, on requests that carry a valid token. A token is refused once its user's token version
 * has moved on (a reset, a password change or a deactivation), and a user who must choose a new password can reach only the
 * calls that let them do it. Not a Spring bean: WebSecurityConfig adds it to the security chain only.
 */
public class SessionGuard extends OncePerRequestFilter {

    /** Calls a user may make while they still have a temporary password */
    private static final List<String> WHILE_CHANGING = List.of("/api/v1/auth/password", "/api/v1/auth/me", "/api/v1/auth/refresh",
            "/api/v1/auth/theme");

    private record Row(int tokenVersion, boolean active, boolean mustChange) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public SessionGuard(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String header = request.getHeader("Authorization");
        if (auth == null || !auth.isAuthenticated() || header == null || !header.startsWith("Bearer ")) {
            chain.doFilter(request, response);
            return;
        }
        Integer tokenVersion = tokenVersion(header.substring(7).trim());
        List<Row> rows = jdbc.query(
                "SELECT token_version, active, must_change_password FROM common.users WHERE lower(email) = lower(?)",
                (rs, i) -> new Row(rs.getInt("token_version"), rs.getBoolean("active"), rs.getBoolean("must_change_password")),
                auth.getName());
        if (tokenVersion == null || rows.isEmpty() || !rows.get(0).active() || rows.get(0).tokenVersion() != tokenVersion) {
            refuse(response, 401, "token_revoked", "Your session has ended. Sign in again.");
            return;
        }
        String uri = request.getRequestURI();
        boolean allowed = WHILE_CHANGING.stream().anyMatch(uri::endsWith);
        if (rows.get(0).mustChange() && !allowed) {
            refuse(response, 403, "password_change_required", "Choose a new password first.");
            return;
        }
        chain.doFilter(request, response);
    }

    /** The "tv" claim of a token that ms-core has already checked. Null when the token has no version (an older token). */
    private Integer tokenVersion(String token) {
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return claims.has("tv") ? claims.get("tv").asInt() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void refuse(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write(json.writeValueAsString(Map.of("error", code, "message", message)));
    }
}
