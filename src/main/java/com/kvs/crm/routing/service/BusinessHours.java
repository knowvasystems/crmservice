package com.kvs.crm.routing.service;

import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Set;

/**
 * The company's opening hours in IST (Mon-Sat 10:00-19:00). Each rep's own shift comes from rep_shift; see LoadCalculator.
 * The values match 04-routing-engine.md. Moving them into configuration is a Day 3 task.
 */
@Component
public class BusinessHours {

    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    static final LocalTime OPEN = LocalTime.of(10, 0);
    static final LocalTime CLOSE = LocalTime.of(19, 0);
    static final Set<DayOfWeek> DAYS = EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.SATURDAY);
    static final Duration FIRST_REPLY_SLA = Duration.ofMinutes(5);

    public boolean isOpen(Instant now) {
        ZonedDateTime local = now.atZone(ZONE);
        LocalTime t = local.toLocalTime();
        return DAYS.contains(local.getDayOfWeek()) && !t.isBefore(OPEN) && t.isBefore(CLOSE);
    }

    /** The next moment the business opens after now */
    public Instant nextOpening(Instant now) {
        LocalDate day = now.atZone(ZONE).toLocalDate();
        for (int i = 0; i <= 8; i++) {
            LocalDate d = day.plusDays(i);
            if (DAYS.contains(d.getDayOfWeek())) {
                Instant opening = d.atTime(OPEN).atZone(ZONE).toInstant();
                if (opening.isAfter(now)) {
                    return opening;
                }
            }
        }
        throw new IllegalStateException("No business day found in the next 8 days");
    }

    /** First-reply deadline: 5 minutes from now in business hours, otherwise 5 minutes after the next opening */
    public Instant slaDeadline(Instant now) {
        return (isOpen(now) ? now : nextOpening(now)).plus(FIRST_REPLY_SLA);
    }
}
