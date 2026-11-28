package com.kvs.crm.routing.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Assigns queued leads, oldest first, until no rep can take the next one */
@Service
public class QueueDrain {

    static final int BATCH = 50;

    private record Queued(UUID dealId, String product, String language) {
    }

    private final JdbcTemplate jdbc;
    private final LoadCalculator loads;
    private final RoutingEngine routing;

    public QueueDrain(JdbcTemplate jdbc, LoadCalculator loads, RoutingEngine routing) {
        this.jdbc = jdbc;
        this.loads = loads;
        this.routing = routing;
    }

    /** Returns how many queued leads were assigned */
    public int drain(Instant now) {
        List<Queued> queue = jdbc.query(
                "SELECT d.id, d.product, c.language FROM lead_routing r "
                        + "JOIN deals d ON d.id = r.deal_id JOIN contacts c ON c.id = d.contact_id "
                        + "WHERE r.queued_at IS NOT NULL AND d.status = 'open' AND d.assigned_to IS NULL "
                        + "ORDER BY r.queued_at LIMIT ?",
                (rs, i) -> new Queued(rs.getObject("id", UUID.class), rs.getString("product"), rs.getString("language")),
                BATCH);
        int assigned = 0;
        for (Queued lead : queue) {
            // Re-read the loads for every lead: each assignment changes them
            if (RoutingPolicy.choose(loads.snapshot(now), Set.of(), lead.language(), lead.product()).isEmpty()) {
                break;
            }
            if (routing.route(lead.dealId(), Set.of(), "QUEUE_DRAIN", now).isQueued()) {
                break;
            }
            assigned++;
        }
        return assigned;
    }
}
