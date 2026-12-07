package com.kvs.crm.channel.service;

import com.kvs.crm.routing.service.BusinessHours.Span;
import com.kvs.crm.routing.service.BusinessHours.Week;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The after-hours reply names the tenant's own hours (docs/plans/18-second-tenant.md, S4). No database. */
class AfterHoursTextTest {

    private static final Instant MONDAY_21_IST = Instant.parse("2026-12-07T15:30:00Z");

    @Test
    void theDefaultHoursGiveTheSameTextAsBeforeTheyWereATable() {
        assertThat(WhatsAppInboundProcessor.afterHoursText(Week.defaults(), MONDAY_21_IST)).isEqualTo(
                "Thanks for your message! We are open Mon to Sat, 10:00 AM to 7:00 PM IST. We will reply from Tue 8 Dec, 10:00 AM.");
    }

    @Test
    void aTenantWithOtherHoursIsToldItsOwn() {
        Map<DayOfWeek, Span> days = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek d : new DayOfWeek[] {DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY}) {
            days.put(d, new Span(LocalTime.of(9, 0), LocalTime.of(17, 30)));
        }
        // Friday evening: the next opening is Monday, and the text does not mention Saturday
        assertThat(WhatsAppInboundProcessor.afterHoursText(new Week(days), Instant.parse("2026-12-11T14:30:00Z"))).isEqualTo(
                "Thanks for your message! We are open Mon to Fri, 9:00 AM to 5:30 PM IST. We will reply from Mon 14 Dec, 9:00 AM.");
    }

    @Test
    void theAdminsTextFillsInTheHoursAndTheOpening() {
        assertThat(WhatsAppInboundProcessor.afterHoursText("Closed now. {hours}. Back {opening}!", Week.defaults(), MONDAY_21_IST))
                .isEqualTo("Closed now. Mon to Sat, 10:00 AM to 7:00 PM IST. Back Tue 8 Dec, 10:00 AM!");
        assertThat(WhatsAppInboundProcessor.afterHoursText("No placeholders here", Week.defaults(), MONDAY_21_IST))
                .isEqualTo("No placeholders here");
    }
}
