package com.kvs.crm.channel.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.DeleteMapping;
import java.util.List;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ExotelSettingsService;
import com.kvs.crm.channel.service.ExotelSettingsService.ExotelView;
import com.kvs.crm.channel.service.ExotelSettingsService.RotatedUrls;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** The admin Calls (Exotel) settings. ADMIN only; the check is in the service. */
@RestController
@RequestMapping("/api/v1/channel/settings/exotel")
public class ExotelSettingsController {

    /** The body of an ExoPhone save */
    public record ExophoneBody(String exophone) {
    }

    /** The body of an ExoPhone save, with its label and missed-call WhatsApp number */
    public record ExophoneSaveBody(String exophone, String label, String whatsappPhoneNumberId) {
    }

    private final ExotelSettingsService service;
    private final SettingsRateLimiter limiter;
    private final CurrentUser currentUser;

    public ExotelSettingsController(ExotelSettingsService service, SettingsRateLimiter limiter, CurrentUser currentUser) {
        this.service = service;
        this.limiter = limiter;
        this.currentUser = currentUser;
    }

    @GetMapping
    public ExotelView view(Principal principal) {
        return service.view(currentUser.require(principal));
    }

    @PutMapping
    public ExotelView saveExophone(@RequestBody ExophoneBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return service.saveExophone(caller, body.exophone());
    }

    /** Every ExoPhone of the tenant. */
    @GetMapping("/numbers")
    public List<ExotelSettingsService.ExophoneView> listNumbers(Principal principal) {
        return service.listExophones(currentUser.require(principal));
    }

    /** Adds an ExoPhone to the tenant. */
    @PostMapping("/numbers")
    public ExotelSettingsService.ExophoneView addNumber(@RequestBody ExophoneSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return service.addExophone(caller, body.exophone(), body.label(), body.whatsappPhoneNumberId());
    }

    /** Updates a saved ExoPhone's label and missed-call WhatsApp number. */
    @PutMapping("/numbers/{exophone}")
    public ExotelSettingsService.ExophoneView updateNumber(@PathVariable String exophone, @RequestBody ExophoneSaveBody body,
                                                           Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return service.addExophone(caller, exophone, body.label(), body.whatsappPhoneNumberId());
    }

    @DeleteMapping("/numbers/{exophone}")
    public ResponseEntity<Void> removeNumber(@PathVariable String exophone, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        service.removeExophone(caller, exophone);
        return ResponseEntity.noContent().build();
    }

    /** Returns the two URLs with the new secret. It is not returned again. */
    @PostMapping("/rotate-secret")
    public RotatedUrls rotateSecret(Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return service.rotateSecret(caller);
    }
}
