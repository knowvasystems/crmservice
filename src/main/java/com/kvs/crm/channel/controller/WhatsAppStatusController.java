package com.kvs.crm.channel.controller;

import com.kvs.crm.channel.service.WhatsAppNumberService;
import com.kvs.crm.channel.service.WhatsAppNumberService.StatusView;
import com.kvs.crm.web.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/** The read-only WhatsApp status for managers and admins. It holds no ids and no tokens. */
@RestController
@RequestMapping("/api/v1/channel/whatsapp")
public class WhatsAppStatusController {

    private final WhatsAppNumberService numbers;
    private final CurrentUser currentUser;

    public WhatsAppStatusController(WhatsAppNumberService numbers, CurrentUser currentUser) {
        this.numbers = numbers;
        this.currentUser = currentUser;
    }

    @GetMapping("/status")
    public StatusView status(Principal principal) {
        return numbers.status(currentUser.require(principal));
    }
}
