package com.kvs.crm.inbox.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.inbox.service.WhatsAppCallService;
import com.kvs.crm.web.ApiException;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;

/** WhatsApp voice calls (plan 11): answering and hanging up in the browser, and the admin's calling switch per number. */
@RestController
@RequestMapping("/api/v1")
public class CallController {

    public record AnswerBody(String sdp) {
    }

    public record CallingBody(boolean enabled) {
    }

    public record StartBody(java.util.UUID dealId, String sdp) {
    }

    private final WhatsAppCallService calls;
    private final CurrentUser currentUser;
    private final LeadAccess access;
    private final MetaGraph meta;
    private final ChannelSettings settings;

    public CallController(WhatsAppCallService calls, CurrentUser currentUser, LeadAccess access, MetaGraph meta, ChannelSettings settings) {
        this.calls = calls;
        this.currentUser = currentUser;
        this.access = access;
        this.meta = meta;
        this.settings = settings;
    }

    @GetMapping("/calls/ringing")
    public List<Map<String, Object>> ringing(Principal principal) {
        return calls.ringing(currentUser.require(principal));
    }

    @PostMapping("/calls/{id}/answer")
    public Map<String, Object> answer(@PathVariable String id, @RequestBody AnswerBody body, Principal principal) {
        return calls.answer(currentUser.require(principal), id, body == null ? null : body.sdp());
    }

    /** Phase 2: may this lead's customer be called now, or asked first? */
    @GetMapping("/leads/{dealId}/call-permission")
    public Map<String, Object> permission(@PathVariable java.util.UUID dealId, Principal principal) {
        return calls.permission(currentUser.require(principal), dealId);
    }

    @PostMapping("/leads/{dealId}/call-permission")
    public ResponseEntity<Void> askPermission(@PathVariable java.util.UUID dealId, Principal principal) {
        calls.askPermission(currentUser.require(principal), dealId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/calls")
    public Map<String, Object> start(@RequestBody StartBody body, Principal principal) {
        if (body == null || body.dealId() == null) {
            throw ApiException.badRequest("deal_required", "Which lead to call is missing");
        }
        return calls.start(currentUser.require(principal), body.dealId(), body.sdp());
    }

    @PostMapping("/calls/{id}/hangup")
    public ResponseEntity<Void> hangup(@PathVariable String id, Principal principal) {
        calls.hangup(currentUser.require(principal), id);
        return ResponseEntity.noContent().build();
    }

    /** Whether calling is on for a number, as Meta has it */
    @GetMapping("/channel/settings/whatsapp/numbers/{phoneNumberId}/calling")
    public Map<String, Object> calling(@PathVariable String phoneNumberId, Principal principal) {
        access.requireAdmin(currentUser.require(principal));
        try {
            JsonNode body = meta.callSettings("call_settings", token(phoneNumberId), phoneNumberId);
            return Map.of("enabled", "ENABLED".equals(body.path("calling").path("status").asText("")));
        } catch (MetaCallException e) {
            throw ApiException.badRequest("meta_error", e.error().message());
        }
    }

    @PutMapping("/channel/settings/whatsapp/numbers/{phoneNumberId}/calling")
    public Map<String, Object> setCalling(@PathVariable String phoneNumberId, @RequestBody CallingBody body, Principal principal) {
        access.requireAdmin(currentUser.require(principal));
        boolean on = body != null && body.enabled();
        try {
            meta.setCalling("call_settings", token(phoneNumberId), phoneNumberId, on);
        } catch (MetaCallException e) {
            throw ApiException.badRequest("meta_error", e.error().message());
        }
        return Map.of("enabled", on);
    }

    private String token(String phoneNumberId) {
        String token = settings.accessToken(phoneNumberId);
        if (token == null || token.isBlank()) {
            throw ApiException.notFound();
        }
        return token;
    }
}
