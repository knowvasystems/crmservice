package com.kvs.crm.channel.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * WhatsApp settings. Both values default to blank, and blank means reject: a missing app secret refuses every webhook
 * POST, and a missing verify token refuses the handshake. Nothing here is a usable default.
 */
@ConfigurationProperties(prefix = "crm.whatsapp")
public record WhatsAppProperties(String appSecret, String verifyToken) {

    public WhatsAppProperties {
        appSecret = appSecret == null ? "" : appSecret;
        verifyToken = verifyToken == null ? "" : verifyToken;
    }
}
