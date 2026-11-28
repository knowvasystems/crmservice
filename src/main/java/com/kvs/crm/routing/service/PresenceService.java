package com.kvs.crm.routing.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** A rep's own status and heartbeat. Going ONLINE drains the queue at once. */
@Service
public class PresenceService {

    static final Set<String> STATUSES = Set.of("ONLINE", "BREAK", "OFFLINE");

    private final JdbcTemplate jdbc;
    private final QueueDrain drain;

    public PresenceService(JdbcTemplate jdbc, QueueDrain drain) {
        this.jdbc = jdbc;
        this.drain = drain;
    }

    /** LEAVE is set by a manager, not by the rep, so it is refused here */
    public void setStatus(UUID userId, String status, Instant now) {
        if (!STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be ONLINE, BREAK or OFFLINE");
        }
        int updated = jdbc.update(
                "UPDATE rep_profile SET status = ?, status_changed_at = ?, last_seen_at = ? "
                        + "WHERE user_id = ? AND status <> 'LEAVE'",
                status, Timestamp.from(now), Timestamp.from(now), userId);
        if (updated == 0) {
            throw new IllegalStateException("No rep profile to update, or the rep is on leave");
        }
        if ("ONLINE".equals(status)) {
            drain.drain(now);
        }
    }

    public void heartbeat(UUID userId, Instant now) {
        jdbc.update("UPDATE rep_profile SET last_seen_at = ? WHERE user_id = ?", Timestamp.from(now), userId);
    }
}
