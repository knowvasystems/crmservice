package com.kvs.crm.contact.controller;

import com.kvs.crm.contact.service.ContactQueryService;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Contacts for managers and admins. Reps get 403. */
@RestController
@RequestMapping("/api/v1/contacts")
public class ContactController {

    private final ContactQueryService contacts;
    private final CurrentUser currentUser;

    public ContactController(ContactQueryService contacts, CurrentUser currentUser) {
        this.contacts = contacts;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String q,
                                          @RequestParam(required = false) String branchId,
                                          @RequestParam(required = false) String consent,
                                          Principal principal) {
        return contacts.list(currentUser.require(principal), q, branchId, consent);
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable UUID id, Principal principal) {
        return contacts.detail(currentUser.require(principal), id);
    }
}
