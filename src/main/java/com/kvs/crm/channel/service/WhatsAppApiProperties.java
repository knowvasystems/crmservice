package com.kvs.crm.channel.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the WhatsApp Cloud API. No token is here: each business number's access token is saved in Settings.
 * The base URL changes only in tests, which point it at a fake Meta server.
 */
@ConfigurationProperties(prefix = "crm.whatsapp-api")
public record WhatsAppApiProperties(String graphVersion, String baseUrl) {

    public WhatsAppApiProperties {
        graphVersion = graphVersion == null || graphVersion.isBlank() ? "v25.0" : graphVersion;
        baseUrl = baseUrl == null || baseUrl.isBlank() ? "https://graph.facebook.com" : baseUrl;
    }
}
