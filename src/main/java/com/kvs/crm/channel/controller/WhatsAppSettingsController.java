package com.kvs.crm.channel.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.SettingsRateLimiter;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.AppView;
import com.kvs.crm.channel.service.WhatsAppAppSettingsService.SaveRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberRequest;
import com.kvs.crm.channel.service.WhatsAppNumberService.NumberView;
import com.kvs.crm.web.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** The admin Settings page's WhatsApp endpoints. ADMIN only; the check is in the services. */
@RestController
@RequestMapping("/api/v1/channel/settings/whatsapp")
public class WhatsAppSettingsController {

    /** The body of an app-level save. toString hides the secrets, so a logged request never shows them. */
    public record AppSaveBody(String appId, String appSecret, String verifyToken) {
        @Override
        public String toString() {
            return "AppSaveBody[appId=" + appId + ", appSecret=***, verifyToken=***]";
        }
    }

    /** The body of a number save. toString hides the token and the PIN. */
    public record NumberSaveBody(String phoneNumberId, String wabaId, String accessToken, String pin) {
        @Override
        public String toString() {
            return "NumberSaveBody[phoneNumberId=" + phoneNumberId + ", wabaId=" + wabaId + ", accessToken=***, pin=***]";
        }
    }

    /** Everything the Settings page shows, in one call. webhookUrl is null until CRM_PUBLIC_URL is set. */
    public record Overview(AppView app, NumberView number, String webhookUrl, Instant lastEventAt, String publicOrigin) {
    }

    private final WhatsAppAppSettingsService app;
    private final WhatsAppNumberService numbers;
    private final SettingsRateLimiter limiter;
    private final CurrentUser currentUser;

    private final String contextPath;

    public WhatsAppSettingsController(WhatsAppAppSettingsService app, WhatsAppNumberService numbers,
                                      SettingsRateLimiter limiter, CurrentUser currentUser,
                                      
                                      @Value("${server.servlet.context-path:}") String contextPath) {
        this.app = app;
        this.numbers = numbers;
        this.limiter = limiter;
        this.currentUser = currentUser;

        this.contextPath = contextPath == null ? "" : contextPath;
    }

    @GetMapping
    public Overview overview(Principal principal) {
        UserRef caller = currentUser.require(principal);
        AppView appView = app.view(caller);
        NumberView number = numbers.view(caller);
        return new Overview(appView, number, webhookUrl(), numbers.lastEventAt(), app.publicOrigin());
    }

    @GetMapping("/app")
    public AppView appSettings(Principal principal) {
        return app.view(currentUser.require(principal));
    }

    @PutMapping("/app")
    public AppView saveApp(@RequestBody AppSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return app.save(caller, new SaveRequest(body.appId(), body.appSecret(), body.verifyToken()));
    }

    @PutMapping("/number")
    public NumberView saveNumber(@RequestBody NumberSaveBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.save(caller, new NumberRequest(body.phoneNumberId(), body.wabaId(), body.accessToken(), body.pin()));
    }

    @PostMapping("/test")
    public NumberView testNumber(Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        return numbers.test(caller);
    }

    /** The public address for the callback and the Exotel URLs. Saved here, so it can change during dev. */
    public record OriginBody(String url) {
    }

    @PutMapping("/public-url")
    public Map<String, String> savePublicUrl(@RequestBody OriginBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        String origin = app.saveCallbackOrigin(caller, body.url());
        return Map.of("origin", origin, "webhookUrl", origin + contextPath + "/api/v1/public/webhooks/whatsapp");
    }

    @DeleteMapping("/number")
    public ResponseEntity<Void> resetNumber(Principal principal) {
        UserRef caller = currentUser.require(principal);
        limiter.check(caller.id());
        numbers.reset(caller);
        return ResponseEntity.noContent().build();
    }

    /** Meta refused a call. The page shows the step, Meta's code and trace ID, and Meta's message. Nothing was saved. */
    @ExceptionHandler(MetaCallException.class)
    public ResponseEntity<Map<String, Object>> metaRefused(MetaCallException e) {
        MetaError error = e.error();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "meta_rejected");
        body.put("step", error.step());
        body.put("code", error.code());
        body.put("subcode", error.subcode());
        body.put("fbtraceId", error.fbtraceId());
        body.put("message", error.message());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    private String webhookUrl() {
        String origin = app.publicOrigin();
        if (origin == null) {
            return null;
        }
        return origin + contextPath + "/api/v1/public/webhooks/whatsapp";
    }
}
