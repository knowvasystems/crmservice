package com.kvs.crm.sales.controller;

import com.kvs.crm.sales.service.LeadTypeSettings;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;

/** Which kinds of lead the account has (docs/plans/22-buy-switch.md). Everyone signed in reads it; only an admin changes it. */
@RestController
@RequestMapping("/api/v1/sales/settings")
public class LeadSettingsController {

    public record Body(Boolean buyEnabled) {
    }

    private final LeadTypeSettings settings;
    private final CurrentUser currentUser;

    public LeadSettingsController(LeadTypeSettings settings, CurrentUser currentUser) {
        this.settings = settings;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Map<String, Object> get(Principal principal) {
        currentUser.require(principal);
        return Map.of("buyEnabled", settings.buyEnabled());
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody(required = false) Body body, Principal principal) {
        return Map.of("buyEnabled", settings.setBuyEnabled(currentUser.require(principal), body == null ? null : body.buyEnabled()));
    }
}
