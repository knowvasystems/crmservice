package com.kvs.crm.automation.controller;

import com.kvs.crm.automation.service.FlowService;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A rep starts a flow for a lead (plan 16, Phase 3): the flows that can start, and starting one */
@RestController
@RequestMapping("/api/v1/leads/{id}")
public class LeadFlowController {

    /** {flowId}: an ACTIVE flow that starts when handed over (MANUAL) */
    public record StartBody(UUID flowId) {
    }

    private final FlowService service;
    private final CurrentUser currentUser;

    public LeadFlowController(FlowService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping("/flows")
    public List<Map<String, Object>> startable(@PathVariable UUID id, Principal principal) {
        return service.startable(currentUser.require(principal), id);
    }

    @PostMapping("/flow")
    public Map<String, Object> start(@PathVariable UUID id, @RequestBody(required = false) StartBody body, Principal principal) {
        return service.startForLead(currentUser.require(principal), id, body == null ? null : body.flowId());
    }
}
