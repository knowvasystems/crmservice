package com.kvs.crm.routing.service;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Time;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The tenant's business hours as Settings shows them, and the admin's change to them (Settings > Hours, plan 18 S4). Anyone
 * signed in may read them; only an admin saves. The hours themselves are read for routing by {@link BusinessHours}.
 */
@Service
public class BusinessHoursService {

    private static final Pattern CLOCK = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);

    /** One weekday: ISO number (1 = Monday), and "HH:mm" times, both null when the business is closed that day. */
    public record Day(int dayOfWeek, String open, String close) {
    }

    /** All seven weekdays, and the same hours in words as the after-hours reply gives them. */
    public record Hours(List<Day> days, String text, String zone) {
    }

    public record SaveRequest(List<Day> days) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final Clock clock;
    private final BusinessHours hours;

    public BusinessHoursService(JdbcTemplate jdbc, LeadAccess access, Clock clock, BusinessHours hours) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
        this.hours = hours;
    }

    public Hours view() {
        BusinessHours.Week week = hours.week();
        List<Day> days = new ArrayList<>();
        for (DayOfWeek d : DayOfWeek.values()) {
            BusinessHours.Span span = week.open().get(d);
            days.add(span == null ? new Day(d.getValue(), null, null) : new Day(d.getValue(), HH_MM.format(span.open()), HH_MM.format(span.close())));
        }
        return new Hours(days, week.describe(), BusinessHours.ZONE.getId());
    }

    @Transactional
    public Hours save(UserRef caller, SaveRequest request) {
        access.requireAdmin(caller);
        if (request == null || request.days() == null || request.days().size() != 7) {
            throw ApiException.badRequest("days_required", "Send all seven days, Monday to Sunday");
        }
        Set<Integer> seen = new HashSet<>();
        List<Day> clean = new ArrayList<>();
        for (Day day : request.days()) {
            if (day == null || day.dayOfWeek() < 1 || day.dayOfWeek() > 7 || !seen.add(day.dayOfWeek())) {
                throw ApiException.badRequest("bad_day", "Each day from 1 (Monday) to 7 (Sunday) must appear once");
            }
            clean.add(normalise(day));
        }
        if (clean.stream().noneMatch(d -> d.open() != null)) {
            throw ApiException.badRequest("no_open_day", "Keep at least one day open");
        }

        // Only the days that differ are written and logged
        BusinessHours.Week before = hours.week();
        List<String> changed = new ArrayList<>();
        for (Day day : clean) {
            DayOfWeek dow = DayOfWeek.of(day.dayOfWeek());
            BusinessHours.Span old = before.open().get(dow);
            boolean same = day.open() == null ? old == null
                    : old != null && HH_MM.format(old.open()).equals(day.open()) && HH_MM.format(old.close()).equals(day.close());
            if (same) {
                continue;
            }
            jdbc.update("INSERT INTO business_hours (day_of_week, open_time, close_time, updated_by, updated_at) VALUES (?, ?, ?, ?, ?) "
                            + "ON CONFLICT (day_of_week) DO UPDATE SET open_time = EXCLUDED.open_time, close_time = EXCLUDED.close_time, "
                            + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                    day.dayOfWeek(), day.open() == null ? null : Time.valueOf(LocalTime.parse(day.open())),
                    day.close() == null ? null : Time.valueOf(LocalTime.parse(day.close())), caller.id(), Timestamp.from(clock.instant()));
            changed.add(dow.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH).toLowerCase(Locale.ENGLISH));
        }
        if (!changed.isEmpty()) {
            jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, 'saved', ?::text[], 'ok', ?)",
                    "business_hours", "{" + String.join(",", changed) + "}", caller.id());
        }
        return view();
    }

    /** A closed day has no times; an open day has both, as "HH:mm", with the close after the open. */
    private static Day normalise(Day day) {
        String open = day.open() == null || day.open().isBlank() ? null : day.open().trim();
        String close = day.close() == null || day.close().isBlank() ? null : day.close().trim();
        if (open == null && close == null) {
            return new Day(day.dayOfWeek(), null, null);
        }
        if (open == null || close == null || !CLOCK.matcher(open).matches() || !CLOCK.matcher(close).matches()) {
            throw ApiException.badRequest("bad_time", "Times look like 10:00, and an open day needs an opening and a closing time");
        }
        if (LocalTime.parse(open).compareTo(LocalTime.parse(close)) >= 0) {
            throw ApiException.badRequest("hours_out_of_order", "Closing time must be after opening time");
        }
        return new Day(day.dayOfWeek(), open, close);
    }
}
