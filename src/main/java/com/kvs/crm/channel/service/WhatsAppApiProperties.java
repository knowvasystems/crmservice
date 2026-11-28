package com.kvs.crm.channel.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outbound WhatsApp Cloud API settings. The access token comes from WA_ACCESS_TOKEN and is never committed.
 * Blank means sends are refused with a clear error, so nothing is ever sent by accident.
 */
@ConfigurationProperties(prefix = "crm.whatsapp-api")
public record WhatsAppApiProperties(String accessToken, String graphVersion) {

    public WhatsAppApiProperties {
        accessToken = accessToken == null ? "" : accessToken;
        graphVersion = graphVersion == null || graphVersion.isBlank() ? "v25.0" : graphVersion;
    }
}
