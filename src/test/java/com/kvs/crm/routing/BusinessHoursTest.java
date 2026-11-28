package com.kvs.crm.routing;

import com.kvs.crm.routing.service.BusinessHours;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class BusinessHoursTest {

    private final BusinessHours hours = new BusinessHours();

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
}
