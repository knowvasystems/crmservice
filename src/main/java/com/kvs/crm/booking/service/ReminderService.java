package com.kvs.crm.booking.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.notification.service.LiveEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reminders 24 h and 2 h before an appointment, and the outcome prompt two hours after it. Each reminder is attempted
 * once: its column is set whether or not WhatsApp accepted it, so a retry never sends twice. A failure is recorded as
 * REMINDER_FAILED and raised as an alert, so the owner can call instead.
 */
@Service
public class ReminderService {

    /** Fixed column names for the two windows (never user input) */
    private static final String COL_24H = "reminder_24h_at";
    private static final String COL_2H = "reminder_2h_at";
    private static final Duration TOLERANCE = Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;
    private final BookingNotifier notifier;
    private final ApplicationEventPublisher events;

    public ReminderService(JdbcTemplate jdbc, BookingNotifier notifier, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.events = events;
    }

    /** Frees expired holds, sends the due reminders and raises the outcome prompts. Returns how many messages were accepted. */
    public int tick(Instant now) {
        releaseExpiredHolds(now);
        int sent = remind(now, Duration.ofHours(24), COL_24H) + remind(now, Duration.ofHours(2), COL_2H);
        needsOutcome(now);
        return sent;
    }

    /** A bot hold that has run out frees its slot: its events go first, then the row */
    int releaseExpiredHolds(Instant now) {
        Timestamp at = Timestamp.from(now);
        jdbc.update("DELETE FROM appointment_event WHERE appointment_id IN "
                + "(SELECT id FROM appointment WHERE status = 'HELD' AND hold_expires_at < ?)", at);
        return jdbc.update("DELETE FROM appointment WHERE status = 'HELD' AND hold_expires_at < ?", at);
    }

    private int remind(Instant now, Duration ahead, String column) {
        String tenant = tenant();
        Instant target = now.plus(ahead);
        List<Map<String, Object>> due = jdbc.queryForList(
                "SELECT a.id, a.contact_id AS \"contactId\", a.deal_id AS \"dealId\", a.start_at AS \"startAt\", "
                        + "d.name AS \"doctor\" FROM appointment a JOIN doctor d ON d.id = a.doctor_id "
                        + "WHERE a.status IN ('BOOKED','CONFIRMED') AND a.start_at BETWEEN ? AND ? AND a." + column + " IS NULL",
                Timestamp.from(target.minus(TOLERANCE)), Timestamp.from(target.plus(TOLERANCE)));
        int sent = 0;
        for (Map<String, Object> row : due) {
            UUID id = (UUID) row.get("id");
            UUID contactId = (UUID) row.get("contactId");
            UUID dealId = (UUID) row.get("dealId");
            String doctor = (String) row.get("doctor");
            Instant startAt = ((Timestamp) row.get("startAt")).toInstant();
            boolean ok = notifier.send(contactId, "appointment_reminder",
                    List.of(notifier.greeting(contactId), doctor, notifier.when(startAt)));
            jdbc.update("UPDATE appointment SET " + column + " = ? WHERE id = ?", Timestamp.from(now), id);
            if (ok) {
                sent++;
                event(tenant, id, "REMINDER_SENT", now);
            } else {
                event(tenant, id, "REMINDER_FAILED", now);
                jdbc.update("INSERT INTO alert (tenant_id, type, deal_id, message, created_at) "
                                + "VALUES (?, 'INTEGRATION_ERROR', ?, ?, ?)",
                        tenant, dealId, "A WhatsApp reminder for " + doctor + " at " + notifier.when(startAt)
                                + " could not be sent. Call the customer.", Timestamp.from(now));
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("appointmentId", id);
                data.put("dealId", dealId);
                events.publishEvent(ownerAndManagers(tenant, dealId, "appointment.reminder_failed", data));
            }
        }
        return sent;
    }

    /** Two hours after the slot, a booked or confirmed appointment asks for its outcome. Once for each appointment. */
    private void needsOutcome(Instant now) {
        String tenant = tenant();
        List<Map<String, Object>> due = jdbc.queryForList(
                "SELECT a.id, a.deal_id AS \"dealId\" FROM appointment a WHERE a.status IN ('BOOKED','CONFIRMED') "
                        + "AND a.start_at <= ? AND NOT EXISTS (SELECT 1 FROM appointment_event e "
                        + "WHERE e.appointment_id = a.id AND e.type = 'NEEDS_OUTCOME')",
                Timestamp.from(now.minus(Duration.ofHours(2))));
        for (Map<String, Object> row : due) {
            UUID id = (UUID) row.get("id");
            UUID dealId = (UUID) row.get("dealId");
            event(tenant, id, "NEEDS_OUTCOME", now);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("appointmentId", id);
            data.put("dealId", dealId);
            events.publishEvent(ownerAndManagers(tenant, dealId, "appointment.needs_outcome", data));
        }
    }

    private LiveEvent ownerAndManagers(String tenant, UUID dealId, String type, Map<String, Object> data) {
        // A lead may have no owner yet, so the value can be null: read the list, never findFirst on it
        List<UUID> owners = jdbc.queryForList("SELECT assigned_to FROM deals WHERE id = ?", UUID.class, dealId);
        UUID owner = owners.isEmpty() ? null : owners.get(0);
        return LiveEvent.toOwnerAndManagers(tenant, owner, type, data);
    }

    private void event(String tenant, UUID appointmentId, String type, Instant now) {
        jdbc.update("INSERT INTO appointment_event (tenant_id, appointment_id, type, created_at) VALUES (?, ?, ?, ?)",
                tenant, appointmentId, type, Timestamp.from(now));
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
