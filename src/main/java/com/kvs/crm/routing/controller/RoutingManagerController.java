package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.ManualAssignService;
import com.kvs.crm.routing.service.TeamBoard;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Clock;
import java.util.UUID;

/** Manager endpoints: the team board, manual reassignment, and a rep's capacity settings */
@RestController
@RequestMapping("/api/v1/routing")
public class RoutingManagerController {

    public record AssignRequest(UUID userId, String note) {
    }

    public record CapacityRequest(Integer maxActiveLeads, Integer maxNewPerHour, String weight) {
    }

    private final TeamBoard team;
    private final ManualAssignService assigns;
    private final CurrentUser currentUser;
    private final LeadAccess access;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RoutingManagerController(TeamBoard team, ManualAssignService assigns, CurrentUser currentUser,
                                    LeadAccess access, JdbcTemplate jdbc, Clock clock) {
        this.team = team;
        this.assigns = assigns;
        this.currentUser = currentUser;
        this.access = access;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/team")
    public ResponseEntity<Object> team(Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        return ResponseEntity.ok(team.board(clock.instant()));
    }

    @PostMapping("/leads/{id}/assign")
    public ResponseEntity<Void> assign(@PathVariable UUID id, @RequestBody AssignRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        assigns.reassign(caller, id, body.userId(), body.note(), clock.instant());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/reps/{userId}")
    public ResponseEntity<Void> capacity(@PathVariable UUID userId, @RequestBody CapacityRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        access.requireManager(caller);
        int updated = jdbc.update(
                "UPDATE rep_profile SET max_active_leads = COALESCE(?, max_active_leads), "
                        + "max_new_per_hour = COALESCE(?, max_new_per_hour), weight = COALESCE(?::numeric, weight) WHERE user_id = ?",
                body.maxActiveLeads(), body.maxNewPerHour(), body.weight(), userId);
        return updated == 0 ? ResponseEntity.notFound().build() : ResponseEntity.noContent().build();
    }
}
