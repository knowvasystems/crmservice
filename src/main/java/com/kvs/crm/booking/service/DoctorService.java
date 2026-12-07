package com.kvs.crm.booking.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Doctors, their weekly hours and time off. Managers only, except reading the list. */
@Service
public class DoctorService {

    /** One block of weekly hours. dayOfWeek is ISO: 1 = Monday. Times look like "10:00". */
    public record Block(int dayOfWeek, String start, String end) {
    }

    /**
     * Fields to create or change. Null means leave as it is on update. A doctor works at one branch: create needs it,
     * and an update moves the doctor when it is given.
     */
    public record Input(String name, String speciality, List<String> languages, Integer slotMinutes, BigDecimal fee,
                        Boolean active, UUID branchId) {
    }

    private record Parsed(int day, LocalTime start, LocalTime end) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;

    public DoctorService(JdbcTemplate jdbc, LeadAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /** Active doctors, optionally for a branch, a speciality and a language */
    public List<Map<String, Object>> list(UserRef caller, UUID branchId, String speciality, String language, boolean includeInactive) {
        if (includeInactive) {
            access.requireManager(caller);
        }
        StringBuilder sql = new StringBuilder("SELECT d.id, d.name, d.speciality, d.languages, d.slot_minutes AS \"slotMinutes\", "
                + "d.fee, d.active, d.branch_id AS \"branchId\", b.name AS \"branchName\" "
                + "FROM doctor d JOIN branch b ON b.id = d.branch_id WHERE d.deleted_at IS NULL AND (d.active OR CAST(? AS boolean))");
        List<Object> args = new ArrayList<>();
        args.add(includeInactive);
        if (branchId != null) {
            sql.append(" AND d.branch_id = ?");
            args.add(branchId);
        }
        if (speciality != null && !speciality.isBlank()) {
            sql.append(" AND lower(d.speciality) = lower(?)");
            args.add(speciality.trim());
        }
        if (language != null && !language.isBlank()) {
            sql.append(" AND ? = ANY(d.languages)");
            args.add(language.trim());
        }
        sql.append(" ORDER BY d.name");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        // text[] comes back as a JDBC Array, which JSON can't write: turn it into a plain list
        for (Map<String, Object> row : rows) {
            Object langs = row.get("languages");
            if (langs instanceof java.sql.Array array) {
                try {
                    row.put("languages", List.of((String[]) array.getArray()));
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException("Could not read a doctor's languages", e);
                }
            }
        }
        return rows;
    }

    @Transactional
    public UUID create(UserRef caller, Input in) {
        access.requireManager(caller);
        validate(in, true);
        requireActiveBranch(in.branchId());
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        return jdbc.queryForObject("INSERT INTO doctor (tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
                UUID.class, tenant, in.name().trim(), in.speciality().trim(), languagesArray(in.languages()),
                in.slotMinutes() == null ? 15 : in.slotMinutes(), in.fee(), in.active() == null || in.active(), in.branchId());
    }

    @Transactional
    public void update(UserRef caller, UUID doctorId, Input in) {
        access.requireManager(caller);
        validate(in, false);
        if (in.branchId() != null) {
            requireActiveBranch(in.branchId());
        }
        int updated = jdbc.update("UPDATE doctor SET name = COALESCE(?, name), speciality = COALESCE(?, speciality), "
                        + "languages = COALESCE(?, languages), slot_minutes = COALESCE(?, slot_minutes), "
                        + "fee = COALESCE(?, fee), active = COALESCE(?, active), branch_id = COALESCE(?, branch_id) "
                        + "WHERE id = ? AND deleted_at IS NULL",
                in.name() == null ? null : in.name().trim(), in.speciality() == null ? null : in.speciality().trim(),
                in.languages() == null ? null : languagesArray(in.languages()), in.slotMinutes(), in.fee(), in.active(),
                in.branchId(), doctorId);
        if (updated == 0) {
            throw ApiException.notFound();
        }
    }

    /**
     * Deletes a doctor (soft: the row stays, so its appointments keep their doctor). Refused while the doctor has a live
     * appointment dated today (IST) or later: the manager cancels or moves it first. Earlier days do not block.
     */
    @Transactional
    public void delete(UserRef caller, UUID doctorId, Instant now) {
        access.requireManager(caller);
        requireDoctor(doctorId);
        Timestamp fromToday = Timestamp.from(LocalDate.ofInstant(now, BusinessHours.ZONE).atStartOfDay(BusinessHours.ZONE).toInstant());
        Integer open = jdbc.queryForObject("SELECT count(*) FROM appointment WHERE doctor_id = ? "
                + "AND status IN ('HELD','BOOKED','CONFIRMED') AND start_at >= ?", Integer.class, doctorId, fromToday);
        if (open != null && open > 0) {
            throw ApiException.conflict("doctor_has_open_appointments",
                    "This doctor has " + open + " open appointment(s). Cancel or move them before deleting the doctor.");
        }
        jdbc.update("UPDATE doctor SET active = false, deleted_at = ? WHERE id = ? AND deleted_at IS NULL",
                Timestamp.from(now), doctorId);
    }

    /** Replaces all of a doctor's weekly blocks.Each block ends after it starts, and blocks on one day may not overlap. */
    @Transactional
    public void replaceSchedule(UserRef caller, UUID doctorId, List<Block> blocks) {
        access.requireManager(caller);
        requireDoctor(doctorId);
        List<Parsed> parsed = parse(blocks);
        jdbc.update("DELETE FROM doctor_schedule WHERE doctor_id = ?", doctorId);
        for (Parsed p : parsed) {
            jdbc.update("INSERT INTO doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time) "
                    + "SELECT tenant_id, id, ?, ?, ? FROM doctor WHERE id = ?", p.day(), p.start(), p.end(), doctorId);
        }
    }

    /** The weekly blocks, sorted by day and start */
    public List<Map<String, Object>> schedule(UUID doctorId) {
        requireDoctor(doctorId);
        return jdbc.queryForList("SELECT day_of_week AS \"dayOfWeek\", to_char(start_time, 'HH24:MI') AS \"start\", "
                + "to_char(end_time, 'HH24:MI') AS \"end\" FROM doctor_schedule WHERE doctor_id = ? "
                + "ORDER BY day_of_week, start_time", doctorId);
    }

    /**
     * Adds time off. Live appointments inside it are not cancelled here: they are returned, so the manager can cancel
     * and notify or move them.
     */
    @Transactional
    public Map<String, Object> addTimeOff(UserRef caller, UUID doctorId, Instant startsAt, Instant endsAt, String reason) {
        access.requireManager(caller);
        requireDoctor(doctorId);
        if (startsAt == null || endsAt == null || !endsAt.isAfter(startsAt)) {
            throw ApiException.badRequest("bad_time_off", "The time off must end after it starts");
        }
        UUID id = jdbc.queryForObject("INSERT INTO doctor_time_off (tenant_id, doctor_id, starts_at, ends_at, reason) "
                        + "SELECT tenant_id, id, ?, ?, ? FROM doctor WHERE id = ? RETURNING id", UUID.class,
                Timestamp.from(startsAt), Timestamp.from(endsAt), reason, doctorId);
        List<Map<String, Object>> affected = jdbc.queryForList(
                "SELECT id, start_at AS \"startAt\", end_at AS \"endAt\", status FROM appointment "
                        + "WHERE doctor_id = ? AND start_at < ? AND end_at > ? AND status IN ('HELD','BOOKED','CONFIRMED') "
                        + "ORDER BY start_at",
                doctorId, Timestamp.from(endsAt), Timestamp.from(startsAt));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("affectedAppointments", affected);
        return out;
    }

    /** Time off that has not ended yet, soonest first */
    public List<Map<String, Object>> timeOff(UserRef caller, UUID doctorId, Instant now) {
        access.requireManager(caller);
        requireDoctor(doctorId);
        return jdbc.queryForList("SELECT id, starts_at AS \"startsAt\", ends_at AS \"endsAt\", reason FROM doctor_time_off "
                + "WHERE doctor_id = ? AND ends_at > ? ORDER BY starts_at", doctorId, Timestamp.from(now));
    }

    @Transactional
    public void removeTimeOff(UserRef caller, UUID doctorId, UUID timeOffId) {
        access.requireManager(caller);
        int removed = jdbc.update("DELETE FROM doctor_time_off WHERE id = ? AND doctor_id = ?", timeOffId, doctorId);
        if (removed == 0) {
            throw ApiException.notFound();
        }
    }

    /** A doctor works at one branch, and it must be an active branch of the tenant */
    private void requireActiveBranch(UUID branchId) {
        if (branchId == null) {
            throw ApiException.badRequest("branch_required", "A doctor works at one branch");
        }
        Integer count = jdbc.queryForObject("SELECT count(*) FROM branch WHERE id = ? AND active", Integer.class, branchId);
        if (count == null || count == 0) {
            throw ApiException.badRequest("bad_branch", "Choose an active branch for the doctor");
        }
    }

    private void requireDoctor(UUID doctorId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM doctor WHERE id = ?", Integer.class, doctorId);
        if (count == null || count == 0) {
            throw ApiException.notFound();
        }
    }

    private static void validate(Input in, boolean creating) {
        if (creating && (in.name() == null || in.name().isBlank())) {
            throw ApiException.badRequest("name_required", "A doctor needs a name");
        }
        if (creating && (in.speciality() == null || in.speciality().isBlank())) {
            throw ApiException.badRequest("speciality_required", "A doctor needs a speciality");
        }
        if (in.name() != null && in.name().isBlank()) {
            throw ApiException.badRequest("name_required", "A doctor needs a name");
        }
        if (in.slotMinutes() != null && (in.slotMinutes() < 5 || in.slotMinutes() > 120)) {
            throw ApiException.badRequest("bad_slot_length", "Slot length must be between 5 and 120 minutes");
        }
        if (in.fee() != null && in.fee().signum() < 0) {
            throw ApiException.badRequest("bad_fee", "The fee cannot be negative");
        }
    }

    private static String[] languagesArray(List<String> languages) {
        return languages == null ? new String[0] : languages.stream().map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static List<Parsed> parse(List<Block> blocks) {
        List<Parsed> out = new ArrayList<>();
        for (Block b : blocks == null ? List.<Block>of() : blocks) {
            if (b.dayOfWeek() < 1 || b.dayOfWeek() > 7) {
                throw ApiException.badRequest("bad_block", "dayOfWeek must be 1 (Monday) to 7 (Sunday)");
            }
            LocalTime start = time(b.start());
            LocalTime end = time(b.end());
            if (!end.isAfter(start)) {
                throw ApiException.badRequest("bad_block", "A block must end after it starts");
            }
            out.add(new Parsed(b.dayOfWeek(), start, end));
        }
        for (Parsed a : out) {
            for (Parsed b : out) {
                if (a != b && a.day() == b.day() && a.start().isBefore(b.end()) && b.start().isBefore(a.end())) {
                    throw ApiException.badRequest("bad_block", "Blocks on the same day may not overlap");
                }
            }
        }
        return out;
    }

    private static LocalTime time(String s) {
        try {
            return LocalTime.parse(s);
        } catch (DateTimeParseException | NullPointerException e) {
            throw ApiException.badRequest("bad_time", "Times look like 10:00");
        }
    }
}
