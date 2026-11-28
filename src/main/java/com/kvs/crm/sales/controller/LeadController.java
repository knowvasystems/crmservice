package com.kvs.crm.sales.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.sales.service.LeadQueryService;
import com.kvs.crm.sales.service.LeadStageService;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/leads")
public class LeadController {

    /** A partial update: fields left out are not changed */
    public record LeadPatch(String stage, String status, String lostReason, BigDecimal value, String product,
                            Instant nextFollowUpAt, String notes, Integer version) {
    }

    private final LeadQueryService queries;
    private final LeadStageService stages;
    private final CurrentUser currentUser;
    private final Clock clock;

    public LeadController(LeadQueryService queries, LeadStageService stages, CurrentUser currentUser, Clock clock) {
        this.queries = queries;
        this.stages = stages;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    @GetMapping
    public ResponseEntity<Object> list(@RequestParam(required = false) String scope,
                                       @RequestParam(required = false) String stage,
                                       @RequestParam(required = false) String q,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "50") int size,
                                       Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(queries.list(caller, scope, stage, q, page, size, clock.instant()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Object> detail(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Object> patch(@PathVariable UUID id, @RequestBody LeadPatch body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        stages.patch(caller, id, new LeadStageService.Patch(body.stage(), body.status(), body.lostReason(), body.value(),
                body.product(), body.nextFollowUpAt(), body.notes(), body.version()), clock.instant());
        return ResponseEntity.ok(queries.detail(caller, id, clock.instant()));
    }
}
