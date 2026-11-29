package com.kvs.crm.booking.service;

import com.kvs.crm.routing.service.BusinessHours;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure slot arithmetic, with no database: cuts a day's weekly hours into fixed slots and tells whether two spans
 * overlap. Times are IST (BusinessHours.ZONE), so slots never shift with the clock.
 */
public final class SlotMath {

    /** One block of weekly hours on a day, local time */
    public record Block(LocalTime start, LocalTime end) {
    }

    /** A bookable span */
    public record Slot(Instant startAt, Instant endAt) {
    }

    private SlotMath() {
    }

    /**
     * Cuts the blocks of one day into slots of slotMinutes. Only slots that start at or after earliest and before
     * latest are kept. A block shorter than one slot yields nothing.
     */
    public static List<Slot> cut(LocalDate day, List<Block> blocks, int slotMinutes, Instant earliest, Instant latest) {
        Duration length = Duration.ofMinutes(slotMinutes);
        List<Slot> slots = new ArrayList<>();
        for (Block block : blocks) {
            LocalTime t = block.start();
            while (!t.plusMinutes(slotMinutes).isAfter(block.end()) && t.plusMinutes(slotMinutes).isAfter(t)) {
                Instant start = day.atTime(t).atZone(BusinessHours.ZONE).toInstant();
                if (!start.isBefore(earliest) && start.isBefore(latest)) {
                    slots.add(new Slot(start, start.plus(length)));
                }
                t = t.plusMinutes(slotMinutes);
            }
        }
        return slots;
    }

    /** Two half-open spans overlap when each starts before the other ends */
    public static boolean overlaps(Instant aStart, Instant aEnd, Instant bStart, Instant bEnd) {
        return aStart.isBefore(bEnd) && bStart.isBefore(aEnd);
    }
}
