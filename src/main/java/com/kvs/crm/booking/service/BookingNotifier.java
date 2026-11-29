package com.kvs.crm.booking.service;

import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.routing.service.BusinessHours;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Sends the booking templates to a customer. A failed send is reported as false, never thrown: the booking or the
 * cancel has already been saved, and the caller records the failure. Templates never carry the visit reason.
 */
@Service
public class BookingNotifier {

    static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM h:mm a", Locale.ENGLISH);

    private final ContactMessenger messenger;
    private final BookingSettings settings;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public BookingNotifier(ContactMessenger messenger, BookingSettings settings, JdbcTemplate jdbc, Clock clock) {
        this.messenger = messenger;
        this.settings = settings;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** True when WhatsApp accepted the message */
    public boolean send(UUID contactId, String template, List<String> params) {
        return failure(contactId, template, params) == null;
    }

    /**
     * Sends the template. Returns null when WhatsApp accepted it, otherwise the reason (Meta's error text when it gave one),
     * so the appointment's event log can say why a customer was not told.
     */
    public String failure(UUID contactId, String template, List<String> params) {
        try {
            // Inside the customer's 24-hour window the same text goes free-form (docs/plans/08-appointment-booking.md);
            // outside it WhatsApp only accepts an approved template.
            // Each message is stored in the conversation, so the thread shows what the customer was sent.
            Instant now = clock.instant();
            String text = freeForm(template, params);
            if (insideWindow(contactId)) {
                messenger.sendTextRecorded(contactId, text, now);
            } else {
                messenger.sendTemplateRecorded(contactId, template, params, text, now);
            }
            return null;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return message.length() > 300 ? message.substring(0, 300) : message;
        }
    }

    /** The customer wrote to us within the last 24 hours, on any of the tenant's numbers */
    private boolean insideWindow(UUID contactId) {
        Timestamp last = jdbc.queryForObject("SELECT max(last_inbound_at) FROM conversations WHERE contact_id = ?",
                Timestamp.class, contactId);
        return last != null && last.toInstant().isAfter(clock.instant().minus(Duration.ofHours(24)));
    }

    /** The body of each booking template, with the same parameters, for a free-form reply */
    static String freeForm(String template, List<String> p) {
        return switch (template) {
            case "appointment_confirmation" -> "Hi %s, your appointment with %s is booked for %s. Branch: %s."
                    .formatted(p.get(0), p.get(1), p.get(2), p.get(3));
            case "appointment_reminder" -> "Hi %s, a reminder of your appointment with %s on %s. Please arrive 10 minutes early."
                    .formatted(p.get(0), p.get(1), p.get(2));
            case "appointment_cancelled" -> "Hi %s, your appointment with %s on %s is cancelled. Reply here to book another time."
                    .formatted(p.get(0), p.get(1), p.get(2));
            default -> throw new IllegalArgumentException("No free-form text for template " + template);
        };
    }

    /** The customer's first name for a message, or "there" when WhatsApp gave no name */
    public String greeting(UUID contactId) {
        String name = jdbc.queryForObject("SELECT name FROM contacts WHERE id = ?", String.class, contactId);
        if (name == null || name.isBlank()) {
            return "there";
        }
        return name.trim().split("\\s+")[0];
    }

    /** A time in the clinic's zone, for example "Sat 7 Dec 10:30 AM" */
    public String when(Instant at) {
        return at.atZone(BusinessHours.ZONE).format(WHEN);
    }

    public String clinic() {
        return settings.clinicName();
    }
}
