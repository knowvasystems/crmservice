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
    private final String clinicName;

    public BookingSettings(@Value("${crm.booking.min-notice-minutes:60}") int minNoticeMinutes,
                           @Value("${crm.booking.horizon-days:14}") int horizonDays,
                           @Value("${crm.booking.clinic-name:our clinic}") String clinicName) {
        this.minNoticeMinutes = minNoticeMinutes;
        this.horizonDays = horizonDays;
        this.clinicName = clinicName;
    }

    /** A slot must start at least this many minutes from now */
    public int minNoticeMinutes() {
        return minNoticeMinutes;
    }

    /** Slots are offered only this many days ahead */
    public int horizonDays() {
        return horizonDays;
    }

    /** Used in the confirmation template ({{4}}) */
    public String clinicName() {
        return clinicName;
    }
}
