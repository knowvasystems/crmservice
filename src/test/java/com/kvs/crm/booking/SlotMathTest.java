package com.kvs.crm.booking;

import com.kvs.crm.booking.service.SlotMath;
import com.kvs.crm.booking.service.SlotMath.Block;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Slot arithmetic without a database: blocks cut into slots, notice and horizon edges, and overlaps */
class SlotMathTest {

    /** Monday 7 Dec 2026 in IST (UTC+5:30) */
    static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);
    static final Instant FAR_PAST = Instant.parse("2000-01-01T00:00:00Z");
    static final Instant FAR_FUTURE = Instant.parse("2100-01-01T00:00:00Z");

    private static Block block(String start, String end) {
        return new Block(LocalTime.parse(start), LocalTime.parse(end));
    }

    @Test
    void aBlockIsCutIntoSlotsOfTheDoctorsLength() {
        List<SlotMath.Slot> slots = SlotMath.cut(MONDAY, List.of(block("10:00", "11:00")), 15, FAR_PAST, FAR_FUTURE);
        assertThat(slots).hasSize(4);
        assertThat(slots.get(0).startAt()).isEqualTo(Instant.parse("2026-12-07T04:30:00Z"));
        assertThat(slots.get(0).endAt()).isEqualTo(Instant.parse("2026-12-07T04:45:00Z"));
        assertThat(slots.get(3).endAt()).isEqualTo(Instant.parse("2026-12-07T05:30:00Z"));
    }

    @Test
    void aBlockShorterThanOneSlotYieldsNothing() {
        assertThat(SlotMath.cut(MONDAY, List.of(block("10:00", "10:10")), 15, FAR_PAST, FAR_FUTURE)).isEmpty();
    }

    @Test
    void aPartialSlotAtTheEndOfABlockIsDropped() {
        // 10:00-10:40 with 15-minute slots: 10:00-10:15 and 10:15-10:30 fit; 10:30-10:45 runs past the block
        assertThat(SlotMath.cut(MONDAY, List.of(block("10:00", "10:40")), 15, FAR_PAST, FAR_FUTURE)).hasSize(2);
    }

    @Test
    void severalBlocksOnOneDayEachGetTheirOwnSlots() {
        List<SlotMath.Slot> slots = SlotMath.cut(MONDAY,
                List.of(block("10:00", "11:00"), block("16:00", "17:00")), 30, FAR_PAST, FAR_FUTURE);
        assertThat(slots).hasSize(4);
    }

    @Test
    void slotsStartingBeforeTheEarliestTimeAreDropped() {
        Instant earliest = Instant.parse("2026-12-07T06:30:00Z"); // 12:00 IST, the minimum notice after 11:00
        List<SlotMath.Slot> slots = SlotMath.cut(MONDAY, List.of(block("10:00", "13:00")), 15, earliest, FAR_FUTURE);
        assertThat(slots).allMatch(s -> !s.startAt().isBefore(earliest));
        assertThat(slots.get(0).startAt()).isEqualTo(earliest);
    }

    @Test
    void slotsStartingAtOrAfterTheLatestTimeAreDropped() {
        Instant latest = Instant.parse("2026-12-07T05:00:00Z"); // 10:30 IST
        List<SlotMath.Slot> slots = SlotMath.cut(MONDAY, List.of(block("10:00", "11:00")), 15, FAR_PAST, latest);
        assertThat(slots).hasSize(2);
        assertThat(slots).allMatch(s -> s.startAt().isBefore(latest));
    }

    @Test
    void aDayWithNoBlocksHasNoSlots() {
        assertThat(SlotMath.cut(MONDAY, List.of(), 15, FAR_PAST, FAR_FUTURE)).isEmpty();
    }

    @Test
    void overlapIsHalfOpen() {
        Instant a = Instant.parse("2026-12-07T04:30:00Z");
        Instant b = Instant.parse("2026-12-07T04:45:00Z");
        Instant c = Instant.parse("2026-12-07T04:45:00Z");
        Instant d = Instant.parse("2026-12-07T05:00:00Z");
        assertThat(SlotMath.overlaps(a, b, c, d)).as("back to back does not overlap").isFalse();
        assertThat(SlotMath.overlaps(a, b, a, b)).as("the same span overlaps").isTrue();
        assertThat(SlotMath.overlaps(a, d, b, c)).as("a span inside another overlaps").isTrue();
    }
}
