package com.kvs.crm.auth.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.channel.service.SendingNumber;
import com.kvs.crm.channel.service.WhatsAppClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sends the forgot-password code as the approved authentication template (plan 12, Phase 3). The code goes straight to
 * WhatsApp: it is not stored in a conversation, so it never shows in the inbox. The template name, language and button
 * are settings, so they can follow the template as it was approved in WhatsApp Manager.
 */
@Component
public class WhatsAppRecoveryCodeSender implements RecoveryCodeSender {

    private final WhatsAppClient client;
    private final SendingNumber sending;
    private final String template;
    private final String language;
    private final boolean copyCodeButton;

    public WhatsAppRecoveryCodeSender(WhatsAppClient client, SendingNumber sending,
                                      @Value("${crm.password-recovery.template:verify_password_recovery}") String template,
                                      @Value("${crm.password-recovery.language:en}") String language,
                                      @Value("${crm.password-recovery.copy-code-button:true}") boolean copyCodeButton) {
        this.client = client;
        this.sending = sending;
        this.template = template;
        this.language = language;
        this.copyCodeButton = copyCodeButton;
    }

    @Override
    public void send(String tenantId, String phoneDigits, String code) {
        // The tenant's number and its saved access token live in the tenant schema, so the send runs as that tenant
        TenantContext.runAs(tenantId, () -> {
            String from = sending.forTenant();
            client.sendAuthenticationTemplate(from, phoneDigits, template, language, code, copyCodeButton);
        });
    }
}
