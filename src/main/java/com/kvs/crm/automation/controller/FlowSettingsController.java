package com.kvs.crm.automation.controller;

import com.kvs.crm.automation.service.FlowSettingsService;
import com.kvs.crm.automation.service.FlowSettingsService.EngineBody;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/** Which engine answers a new lead: the bot or the flows (plan 16). Admins only (checked in the service). */
@RestController
@RequestMapping("/api/v1/automation/engine")
public class FlowSettingsController {

    private final FlowSettingsService service;
    private final CurrentUser currentUser;

    public FlowSettingsController(FlowSettingsService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Map<String, Object> get(Principal principal) {
        return service.engine(currentUser.require(principal));
    }

    /** {"engine": "FLOW"} turns flows on (creating the Lead intake flow if needed); "BOT" turns them off */
    @PutMapping
    public Map<String, Object> set(@RequestBody EngineBody body, Principal principal) {
        return service.setEngine(currentUser.require(principal), body);
    }
}
