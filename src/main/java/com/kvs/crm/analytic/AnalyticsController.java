package com.kvs.crm.analytic;

import com.kvs.crm.routing.service.BusinessHours;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** KPIs for the manager's KPI page. Times are ISO-8601 instants; the default range is the last 7 days. */
@RestController
@RequestMapping("/api/v1/analytics")
public class AnalyticsController {

    private final KpiService kpis;
    private final CurrentUser currentUser;
    private final Clock clock;

    public AnalyticsController(KpiService kpis, CurrentUser currentUser, Clock clock) {
        this.kpis = kpis;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    @GetMapping("/kpis")
    public ResponseEntity<Map<String, Object>> kpis(@RequestParam(name = "from", required = false) String from,
                                                    @RequestParam(name = "to", required = false) String to,
                                                    Principal principal) {
        Instant end = parse(to, clock.instant());
        Instant start = parse(from, end.minus(Duration.ofDays(7)));
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("bad_range", "From must be before to");
        }
        return ResponseEntity.ok(kpis.kpis(currentUser.require(principal), start, end));
    }

    /** Your own numbers for the Me page. days=1 is today (from midnight IST); 7 and 30 are rolling. */
    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> mine(@RequestParam(name = "days", defaultValue = "7") int days, Principal principal) {
        if (days != 1 && days != 7 && days != 30) {
            throw ApiException.badRequest("bad_range", "days must be 1, 7 or 30");
        }
        Instant end = clock.instant();
        Instant start = days == 1
                ? end.atZone(BusinessHours.ZONE).toLocalDate().atStartOfDay(BusinessHours.ZONE).toInstant()
                : end.minus(Duration.ofDays(days));
        return ResponseEntity.ok(kpis.mine(currentUser.require(principal), start, end));
    }

    private static Instant parse(String value, Instant fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("bad_range", "Times must be ISO-8601, such as 2026-12-01T00:00:00Z");
        }
    }
}
