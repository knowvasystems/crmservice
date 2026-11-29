package com.kvs.crm.booking.service;

import com.kvs.crm.booking.service.SlotMath.Block;
import com.kvs.crm.booking.service.SlotMath.Slot;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Free slots for a doctor. Free means: inside the weekly hours, not in time off, not held or booked, starting after
 * the minimum notice and inside the horizon. It is a read, so it can race with a booking: the database's EXCLUDE
 * constraint decides, and the loser sees SLOT_TAKEN.
 */
@Service
public class SlotService {

    /** Free slots and the count per day, for the date strip */
    public record FreeSlots(List<Slot> slots, Map<LocalDate, Integer> countByDay) {
    }

    /** A doctor's booking terms that matter to a slot */
    public record DoctorTerms(UUID id, String name, String speciality, int slotMinutes, BigDecimal fee) {
    }

    private final JdbcTemplate jdbc;
    private final BookingSettings settings;
    private final Clock clock;

    public SlotService(JdbcTemplate jdbc, BookingSettings settings, Clock clock) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.clock = clock;
    }

    /** Free slots from one IST date to another, both inclusive. Dates past the horizon are left out. */
    public FreeSlots free(UUID doctorId, LocalDate from, LocalDate to) {
        DoctorTerms doctor = terms(doctorId);
        Instant now = clock.instant();
        Instant earliest = now.plus(Duration.ofMinutes(settings.minNoticeMinutes()));
        Instant latest = now.plus(Duration.ofDays(settings.horizonDays()));
        LocalDate last = to.isAfter(latestDay(now)) ? latestDay(now) : to;

        List<Slot> all = new ArrayList<>();
        Map<LocalDate, Integer> counts = new LinkedHashMap<>();
        if (!last.isBefore(from)) {
            Instant windowStart = from.atStartOfDay(BusinessHours.ZONE).toInstant();
            Instant windowEnd = last.plusDays(1).atStartOfDay(BusinessHours.ZONE).toInstant();
            List<Slot> blocked = blockedSpans(doctorId, windowStart, windowEnd);
            for (LocalDate day = from; !day.isAfter(last); day = day.plusDays(1)) {
                List<Slot> daySlots = new ArrayList<>();
                for (Slot slot : cutDay(doctor, day, earliest, latest)) {
                    if (blocked.stream().noneMatch(b -> SlotMath.overlaps(slot.startAt(), slot.endAt(), b.startAt(), b.endAt()))) {
                        daySlots.add(slot);
                    }
                }
                counts.put(day, daySlots.size());
                all.addAll(daySlots);
            }
        }
        return new FreeSlots(all, counts);
    }

    /**
     * Checks that a requested start is a real slot for the doctor: on the weekly hours, aligned to the slot length,
     * inside notice and horizon, and not in time off. Returns the terms. Booked slots are checked by the EXCLUDE
     * constraint when the row is inserted.
     */
    public DoctorTerms requireBookable(UUID doctorId, Instant startAt) {
        DoctorTerms doctor = terms(doctorId);
        Instant now = clock.instant();
        LocalDate day = startAt.atZone(BusinessHours.ZONE).toLocalDate();
        Instant earliest = now.plus(Duration.ofMinutes(settings.minNoticeMinutes()));
        Instant latest = now.plus(Duration.ofDays(settings.horizonDays()));
        boolean isSlot = cutDay(doctor, day, earliest, latest).stream().anyMatch(s -> s.startAt().equals(startAt));
        if (!isSlot) {
            throw ApiException.badRequest("not_a_slot",
                    "That time is not a bookable slot for this doctor. Pick a time from the free slots.");
        }
        Instant end = startAt.plus(Duration.ofMinutes(doctor.slotMinutes()));
        Integer awayCount = jdbc.queryForObject("SELECT count(*) FROM doctor_time_off WHERE doctor_id = ? "
                + "AND starts_at < ? AND ends_at > ?", Integer.class, doctorId, Timestamp.from(end), Timestamp.from(startAt));
        if (awayCount != null && awayCount > 0) {
            throw ApiException.conflict("SLOT_TAKEN", "The doctor is not available at that time");
        }
        return doctor;
    }

    /** The doctor's terms, or 404 when there is no such doctor */
    public DoctorTerms terms(UUID doctorId) {
        List<DoctorTerms> rows = jdbc.query(
                "SELECT id, name, speciality, slot_minutes, fee FROM doctor WHERE id = ? AND active", (rs, i) ->
                        new DoctorTerms(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("speciality"),
                                rs.getInt("slot_minutes"), rs.getBigDecimal("fee")), doctorId);
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private List<Slot> cutDay(DoctorTerms doctor, LocalDate day, Instant earliest, Instant latest) {
        List<Block> blocks = new ArrayList<>();
        jdbc.query("SELECT start_time, end_time FROM doctor_schedule WHERE doctor_id = ? AND day_of_week = ? "
                        + "ORDER BY start_time",
                rs -> {
                    blocks.add(new Block(rs.getObject("start_time", LocalTime.class), rs.getObject("end_time", LocalTime.class)));
                }, doctor.id(), day.getDayOfWeek().getValue());
        return SlotMath.cut(day, blocks, doctor.slotMinutes(), earliest, latest);
    }

    /** Time off and live appointments that overlap a window, as spans */
    private List<Slot> blockedSpans(UUID doctorId, Instant from, Instant to) {
        List<Slot> spans = new ArrayList<>();
        jdbc.query("SELECT starts_at AS s, ends_at AS e FROM doctor_time_off WHERE doctor_id = ? AND starts_at < ? AND ends_at > ?",
                rs -> {
                    spans.add(new Slot(rs.getTimestamp("s").toInstant(), rs.getTimestamp("e").toInstant()));
                }, doctorId, Timestamp.from(to), Timestamp.from(from));
        // A hold counts only until it expires; the reminder tick deletes expired holds
        jdbc.query("SELECT start_at AS s, end_at AS e FROM appointment WHERE doctor_id = ? AND start_at < ? AND end_at > ? "
                        + "AND (status IN ('BOOKED','CONFIRMED') OR (status = 'HELD' AND hold_expires_at > ?))",
                rs -> {
                    spans.add(new Slot(rs.getTimestamp("s").toInstant(), rs.getTimestamp("e").toInstant()));
                }, doctorId, Timestamp.from(to), Timestamp.from(from), Timestamp.from(clock.instant()));
        return spans;
    }

    private LocalDate latestDay(Instant now) {
        return now.plus(Duration.ofDays(settings.horizonDays())).atZone(BusinessHours.ZONE).toLocalDate();
    }
}
