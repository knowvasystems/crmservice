package com.kvs.crm.booking.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Booking rules from configuration (crm.booking.*). Defaults follow docs/plans/08-appointment-booking.md.
 * Reminders have their own switch, off until the WhatsApp templates are approved. The template names are not here: each
 * tenant binds its own (TemplateBindings, docs/plans/18-second-tenant.md, B4).
 */
@Component
public class BookingSettings {

    private final int minNoticeMinutes;
    private final int horizonDays;

    public BookingSettings(@Value("${crm.booking.min-notice-minutes:60}") int minNoticeMinutes,
                           @Value("${crm.booking.horizon-days:14}") int horizonDays) {
        this.minNoticeMinutes = minNoticeMinutes;
        this.horizonDays = horizonDays;
    }

    /** A slot must start at least this many minutes from now */
    public int minNoticeMinutes() {
        return minNoticeMinutes;
    }

    /** Slots are offered only this many days ahead */
    public int horizonDays() {
        return horizonDays;
    }
}
