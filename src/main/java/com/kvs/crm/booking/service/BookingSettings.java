package com.kvs.crm.booking.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Booking rules from configuration (crm.booking.*). Defaults follow docs/plans/08-appointment-booking.md.
 * Reminders have their own switch, off until the WhatsApp templates are approved.
 */
@Component
public class BookingSettings {

    private final int minNoticeMinutes;
    private final int horizonDays;
    private final String confirmationTemplate;
    private final String rescheduledTemplate;
    private final String reminderTemplate;
    private final String cancelledTemplate;

    public BookingSettings(@Value("${crm.booking.min-notice-minutes:60}") int minNoticeMinutes,
                           @Value("${crm.booking.horizon-days:14}") int horizonDays,
                           @Value("${crm.booking.templates.confirmation:rn_appointment_confirmed}") String confirmationTemplate,
                           @Value("${crm.booking.templates.rescheduled:rn_appointment_rescheduled}") String rescheduledTemplate,
                           @Value("${crm.booking.templates.reminder:appointment_reminder}") String reminderTemplate,
                           @Value("${crm.booking.templates.cancelled:appointment_cancelled}") String cancelledTemplate) {
        this.minNoticeMinutes = minNoticeMinutes;
        this.horizonDays = horizonDays;
        this.confirmationTemplate = confirmationTemplate;
        this.rescheduledTemplate = rescheduledTemplate;
        this.reminderTemplate = reminderTemplate;
        this.cancelledTemplate = cancelledTemplate;
    }

    /** A slot must start at least this many minutes from now */
    public int minNoticeMinutes() {
        return minNoticeMinutes;
    }

    /** Slots are offered only this many days ahead */
    public int horizonDays() {
        return horizonDays;
    }

    /** The approved WhatsApp template name for each booking message */
    public String templateName(BookingNotifier.Use use) {
        return switch (use) {
            case CONFIRMATION -> confirmationTemplate;
            case RESCHEDULED -> rescheduledTemplate;
            case REMINDER -> reminderTemplate;
            case CANCELLED -> cancelledTemplate;
        };
    }
}
