package com.kvs.crm.auth.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Looks up the signed-in user in common.users by the email on their token */
@Component
public class UserDirectory {

    public record UserRef(UUID id, String role) {
        public boolean isManager() {
            return "MANAGER".equals(role) || "ADMIN".equals(role);
        }

        public boolean isAdmin() {
            return "ADMIN".equals(role);
        }
    }

    private final JdbcTemplate jdbc;

    public UserDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRef> byEmail(String email) {
        if (email == null) {
            return Optional.empty();
        }
        List<UserRef> rows = jdbc.query(
                "SELECT id, role FROM common.users WHERE lower(email) = lower(?) AND active",
                (rs, i) -> new UserRef(rs.getObject("id", UUID.class), rs.getString("role")),
                email);
        return rows.stream().findFirst();
    }
}
