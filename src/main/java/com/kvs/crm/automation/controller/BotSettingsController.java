package com.kvs.crm.automation.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.BotSettingsService;
import com.kvs.crm.automation.service.BotSettingsService.Product;
import com.kvs.crm.automation.service.BotSettingsService.ProductBody;
import com.kvs.crm.automation.service.BotSettingsService.Texts;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

/** The Bot page: the questions the bot asks and the products it offers. Admins only (checked in the service). */
@RestController
@RequestMapping("/api/v1/bot")
public class BotSettingsController {

    private final BotSettingsService service;
    private final CurrentUser currentUser;

    public BotSettingsController(BotSettingsService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    @GetMapping("/settings")
    public Texts settings(Principal principal) {
        UserRef caller = currentUser.require(principal);
        return service.texts(caller);
    }

    @PutMapping("/settings")
    public Texts saveSettings(@RequestBody Texts body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return service.saveTexts(caller, body);
    }

    @GetMapping("/products")
    public List<Product> products(Principal principal) {
        UserRef caller = currentUser.require(principal);
        return service.products(caller);
    }

    @PostMapping("/products")
    public ResponseEntity<Product> addProduct(@RequestBody ProductBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return ResponseEntity.status(HttpStatus.CREATED).body(service.addProduct(caller, body));
    }

    @PutMapping("/products/{id}")
    public Product renameProduct(@PathVariable UUID id, @RequestBody ProductBody body, Principal principal) {
        UserRef caller = currentUser.require(principal);
        return service.renameProduct(caller, id, body);
    }

    @DeleteMapping("/products/{id}")
    public ResponseEntity<Void> deleteProduct(@PathVariable UUID id, Principal principal) {
        UserRef caller = currentUser.require(principal);
        service.deleteProduct(caller, id);
        return ResponseEntity.noContent().build();
    }
}
