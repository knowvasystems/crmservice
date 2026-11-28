package com.kvs.crm.exotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.entity.ChannelNumber;
import com.kvs.crm.channel.entity.ChannelNumberId;
import com.kvs.crm.channel.repo.ChannelNumberRepository;
import com.kvs.crm.channel.service.WebhookIntake;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Exotel's two callbacks. Connect answers with the numbers to ring; Passthru reports how the call ended and is handled
 * by a job. Both need the shared secret in ?k=, and both find the tenant from the ExoPhone in To.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/public/webhooks/exotel")
public class ExotelWebhookController {

    static final String PROVIDER = "EXOTEL";

    private final ExotelGuard guard;
    private final ChannelNumberRepository numbers;
    private final ExotelDialService dial;
    private final WebhookIntake intake;
    private final ObjectMapper json;

    public ExotelWebhookController(ExotelGuard guard, ChannelNumberRepository numbers, ExotelDialService dial,
                                   WebhookIntake intake, ObjectMapper json) {
        this.guard = guard;
        this.numbers = numbers;
        this.dial = dial;
        this.intake = intake;
        this.json = json;
    }

    @GetMapping(value = "/connect", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> connect(@RequestParam Map<String, String> all) {
        if (!guard.allowed(all.get("k"))) {
            return ResponseEntity.status(401).build();
        }
        Map<String, String> params = withoutSecret(all);
        Optional<String> tenant = tenantFor(params.get("To"));
        if (tenant.isEmpty()) {
            log.warn("Exotel connect for an ExoPhone this service does not own");
            return ResponseEntity.ok("");
        }
        String numbersToRing = TenantContext.callAs(tenant.get(), () -> dial.dialList(params, Instant.now()));
        return ResponseEntity.ok(numbersToRing);
    }

    @GetMapping("/passthru")
    public ResponseEntity<Void> passthru(@RequestParam Map<String, String> all) {
        if (!guard.allowed(all.get("k"))) {
            return ResponseEntity.status(401).build();
        }
        Map<String, String> params = withoutSecret(all);
        Optional<String> tenant = tenantFor(params.get("To"));
        if (tenant.isEmpty()) {
            log.warn("Exotel passthru for an ExoPhone this service does not own");
            return ResponseEntity.ok().build();
        }
        byte[] body;
        try {
            body = json.writeValueAsBytes(params);
        } catch (Exception e) {
            return ResponseEntity.badRequest().build();
        }
        TenantContext.runAs(tenant.get(), () -> intake.store(PROVIDER, body, ExotelPassthruJob.TYPE));
        return ResponseEntity.ok().build();
    }

    private Optional<String> tenantFor(String to) {
        String externalId = ExotelDialService.digits(to);
        if (externalId.isEmpty()) {
            return Optional.empty();
        }
        return numbers.findById(new ChannelNumberId(PROVIDER, externalId)).map(ChannelNumber::getTenantId);
    }

    /** The secret is checked and then dropped, so it is never stored in webhook_event */
    private static Map<String, String> withoutSecret(Map<String, String> all) {
        Map<String, String> copy = new HashMap<>(all);
        copy.remove("k");
        return copy;
    }
}
