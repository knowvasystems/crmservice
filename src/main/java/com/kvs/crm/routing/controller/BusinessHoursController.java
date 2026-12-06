package com.kvs.crm.routing.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.routing.service.BusinessHoursService;
import com.kvs.crm.routing.service.BusinessHoursService.Hours;
import com.kvs.crm.routing.service.BusinessHoursService.SaveRequest;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** The tenant's business hours. Everyone signed in reads them; only an admin changes them (Settings > Hours). */
@RestController
@RequestMapping("/api/v1/routing/business-hours")
public class BusinessHoursController {

    private final BusinessHoursService service;
    private final CurrentUser currentUser;

    public BusinessHoursController(BusinessHoursService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Hours get() {
        return service.view();
    }

    @PutMapping
    public Hours save(@RequestBody SaveRequest body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return service.save(caller, body);
    }
}
