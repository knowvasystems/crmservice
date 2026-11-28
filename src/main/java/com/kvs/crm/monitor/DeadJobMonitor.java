package com.kvs.crm.monitor;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Raises one INTEGRATION_ERROR alert for each background job that has ended DEAD, so the managers see it on the alerts list.
 * A job is alerted once: the same message is never inserted twice.
 */
@Service
public class DeadJobMonitor {

    static final int MAX_ERROR_CHARS = 200;

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public DeadJobMonitor(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Runs inside a tenant context. Returns how many new alerts were raised. */
    public int alertNewDeadJobs(Instant now) {
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        List<Map<String, Object>> dead = jdbc.queryForList(
                "SELECT job_id, job_type, coalesce(last_error, '') AS last_error FROM job WHERE status = 'DEAD'");
        int raised = 0;
        for (Map<String, Object> job : dead) {
            String message = "Background job " + job.get("job_type") + " failed for good (" + job.get("job_id") + "). "
                    + truncate((String) job.get("last_error"));
            int inserted = jdbc.update(
                    "INSERT INTO alert (tenant_id, type, message, created_at) "
                            + "SELECT ?, 'INTEGRATION_ERROR', ?, ? WHERE NOT EXISTS (SELECT 1 FROM alert WHERE message = ?)",
                    tenant, message, Timestamp.from(now), message);
            if (inserted > 0) {
                raised++;
                events.publishEvent(LiveEvent.toManagers(tenant, "alert.created",
                        Map.of("type", "INTEGRATION_ERROR", "message", message)));
            }
        }
        return raised;
    }

    private static String truncate(String s) {
        return s.length() > MAX_ERROR_CHARS ? s.substring(0, MAX_ERROR_CHARS) : s;
    }
}
