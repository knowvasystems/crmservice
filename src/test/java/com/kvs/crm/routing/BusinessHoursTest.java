package com.kvs.crm.routing;

import com.kvs.crm.routing.service.BusinessHours.Span;
import com.kvs.crm.routing.service.BusinessHours.Week;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The opening-hours logic with no database: the default week, and weeks a tenant might set (plan 18, S4). */
class BusinessHoursTest {

    private final Week hours = Week.defaults();

    private static Span span(String open, String close) {
        return new Span(LocalTime.parse(open), LocalTime.parse(close));
    }

    private static Week week(Object... dayAndSpan) {
        Map<DayOfWeek, Span> days = new EnumMap<>(DayOfWeek.class);
        for (int i = 0; i < dayAndSpan.length; i += 2) {
            days.put((DayOfWeek) dayAndSpan[i], (Span) dayAndSpan[i + 1]);
        }
        return new Week(days);
    }

    @Test
    void openMondayToSaturdayTenToSevenIst() {
        assertThat(hours.isOpen(Instant.parse("2026-12-07T05:30:00Z"))).isTrue();   // Mon 11:00 IST
        assertThat(hours.isOpen(Instant.parse("2026-12-07T15:30:00Z"))).isFalse();  // Mon 21:00 IST
        assertThat(hours.isOpen(Instant.parse("2026-12-05T13:29:00Z"))).isTrue();   // Sat 18:59 IST
        assertThat(hours.isOpen(Instant.parse("2026-12-05T13:30:00Z"))).isFalse(); // Sat 19:00 IST
        assertThat(hours.isOpen(Instant.parse("2026-12-06T05:30:00Z"))).isFalse(); // Sunday
    }

    @Test
    void nextOpeningAfterEveningIsTomorrowTen() {
        // Mon 21:00 IST -> Tue 10:00 IST (04:30 UTC)
        assertThat(hours.nextOpening(Instant.parse("2026-12-07T15:30:00Z")))
                .isEqualTo(Instant.parse("2026-12-08T04:30:00Z"));
    }

    @Test
    void nextOpeningOnSundaySkipsToMonday() {
        assertThat(hours.nextOpening(Instant.parse("2026-12-06T05:30:00Z")))
                .isEqualTo(Instant.parse("2026-12-07T04:30:00Z"));
    }

    @Test
    void slaDeadlineIsFiveMinutesFromNowInHours() {
        Instant now = Instant.parse("2026-12-07T05:30:00Z");
        assertThat(hours.slaDeadline(now)).isEqualTo(Instant.parse("2026-12-07T05:35:00Z"));
    }

    @Test
    void slaDeadlineOutOfHoursIsNextOpeningPlusFiveMinutes() {
        // Mon 21:00 IST -> Tue 10:05 IST
        assertThat(hours.slaDeadline(Instant.parse("2026-12-07T15:30:00Z")))
                .isEqualTo(Instant.parse("2026-12-08T04:35:00Z"));
    }

    @Test
    void theDefaultHoursAreDescribedAsTheReplyAlwaysSaidThem() {
        assertThat(hours.describe()).isEqualTo("Mon to Sat, 10:00 AM to 7:00 PM IST");
    }

    @Test
    void aShortSaturdayChangesTheClosingTimeAndTheWords() {
        Week w = week(DayOfWeek.MONDAY, span("10:00", "19:00"), DayOfWeek.TUESDAY, span("10:00", "19:00"),
                DayOfWeek.WEDNESDAY, span("10:00", "19:00"), DayOfWeek.THURSDAY, span("10:00", "19:00"),
                DayOfWeek.FRIDAY, span("10:00", "19:00"), DayOfWeek.SATURDAY, span("10:00", "14:00"));

        assertThat(w.isOpen(Instant.parse("2026-12-05T08:29:00Z"))).isTrue();    // Sat 13:59 IST
        assertThat(w.isOpen(Instant.parse("2026-12-05T08:30:00Z"))).isFalse();   // Sat 14:00 IST
        // Sat 15:00 IST -> Monday 10:00 IST
        assertThat(w.nextOpening(Instant.parse("2026-12-05T09:30:00Z"))).isEqualTo(Instant.parse("2026-12-07T04:30:00Z"));
        assertThat(w.describe()).isEqualTo("Mon to Fri, 10:00 AM to 7:00 PM; Sat, 10:00 AM to 2:00 PM IST");
    }

    @Test
    void aClosedMiddayDayIsSkippedAndNamedNowhere() {
        // Open Monday, Tuesday and Thursday only
        Week w = week(DayOfWeek.MONDAY, span("09:30", "17:30"), DayOfWeek.TUESDAY, span("09:30", "17:30"),
                DayOfWeek.THURSDAY, span("09:30", "17:30"));

        assertThat(w.isOpen(Instant.parse("2026-12-09T05:30:00Z"))).isFalse();   // Wed 11:00 IST
        // Tue 18:00 IST -> Thursday 09:30 IST, because Wednesday is closed
        assertThat(w.nextOpening(Instant.parse("2026-12-08T12:30:00Z"))).isEqualTo(Instant.parse("2026-12-10T04:00:00Z"));
        assertThat(w.describe()).isEqualTo("Mon to Tue, 9:30 AM to 5:30 PM; Thu, 9:30 AM to 5:30 PM IST");
    }

    @Test
    void aSingleDayAndASundayOnlyWeekAreDescribed() {
        assertThat(week(DayOfWeek.SUNDAY, span("08:00", "12:00")).describe()).isEqualTo("Sun, 8:00 AM to 12:00 PM IST");
        // Sunday only: from Monday 11:00 IST the next opening is Sunday 8:00 IST
        assertThat(week(DayOfWeek.SUNDAY, span("08:00", "12:00")).nextOpening(Instant.parse("2026-12-07T05:30:00Z")))
                .isEqualTo(Instant.parse("2026-12-13T02:30:00Z"));
    }
}
