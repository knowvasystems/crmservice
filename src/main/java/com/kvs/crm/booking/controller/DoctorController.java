package com.kvs.crm.booking.controller;

import com.kvs.crm.booking.service.DoctorService;
import com.kvs.crm.booking.service.DoctorService.Block;
import com.kvs.crm.booking.service.DoctorService.Input;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Doctors, their hours and time off. Anyone signed in can read the list; managers change it. */
@RestController
@RequestMapping("/api/v1/booking/doctors")
public class DoctorController {

    public record DoctorRequest(String name, String speciality, List<String> languages, Integer slotMinutes, BigDecimal fee,
                                Boolean active, UUID branchId) {
    }

    public record ScheduleRequest(List<Block> blocks) {
    }

    public record TimeOffRequest(Instant startsAt, Instant endsAt, String reason) {
    }

    private final DoctorService doctors;
    private final CurrentUser currentUser;

    private final Clock clock;

    public DoctorController(DoctorService doctors, CurrentUser currentUser, Clock clock) {
        this.clock = clock;
        this.doctors = doctors;
        this.currentUser = currentUser;
    }

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(@RequestParam(required = false) UUID branchId,
                                                          @RequestParam(required = false) String speciality,
                                                          @RequestParam(required = false) String language,
                                                          @RequestParam(defaultValue = "false") boolean all, Principal principal) {
        return ResponseEntity.ok(doctors.list(currentUser.require(principal), branchId, speciality, language, all));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody DoctorRequest body, Principal principal) {
        UUID id = doctors.create(currentUser.require(principal), toInput(body));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Void> update(@PathVariable UUID id, @RequestBody DoctorRequest body, Principal principal) {
        doctors.update(currentUser.require(principal), id, toInput(body));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, Principal principal) {
        doctors.delete(currentUser.require(principal), id, clock.instant());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/schedule")
    public ResponseEntity<List<Map<String, Object>>> schedule(@PathVariable UUID id) {
        return ResponseEntity.ok(doctors.schedule(id));
    }

    @PutMapping("/{id}/schedule")
    public ResponseEntity<Void> replaceSchedule(@PathVariable UUID id, @RequestBody ScheduleRequest body, Principal principal) {
        doctors.replaceSchedule(currentUser.require(principal), id, body.blocks());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/time-off")
    public ResponseEntity<List<Map<String, Object>>> timeOff(@PathVariable UUID id, Principal principal) {
        return ResponseEntity.ok(doctors.timeOff(currentUser.require(principal), id, clock.instant()));
    }

    @PostMapping("/{id}/time-off")
    public ResponseEntity<Map<String, Object>> addTimeOff(@PathVariable UUID id, @RequestBody TimeOffRequest body, Principal principal) {
        Map<String, Object> out = doctors.addTimeOff(currentUser.require(principal), id, body.startsAt(), body.endsAt(), body.reason());
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    @DeleteMapping("/{id}/time-off/{offId}")
    public ResponseEntity<Void> removeTimeOff(@PathVariable UUID id, @PathVariable UUID offId, Principal principal) {
        doctors.removeTimeOff(currentUser.require(principal), id, offId);
        return ResponseEntity.noContent().build();
    }

    private static Input toInput(DoctorRequest b) {
        return new Input(b.name(), b.speciality(), b.languages(), b.slotMinutes(), b.fee(), b.active(), b.branchId());
    }
}
