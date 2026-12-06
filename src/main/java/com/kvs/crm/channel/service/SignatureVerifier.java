package com.kvs.crm.channel.service;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Checks Meta's X-Hub-Signature-256 over the raw request body, against each tenant's own App Secret. The answer is the set of
 * tenants whose secret signed the body, and the webhook accepts an event only for a number owned by one of them. Fails closed:
 * a tenant with no App Secret never matches, and with no match at all the request is refused.
 */
@Component
public class SignatureVerifier {

    private static final String PREFIX = "sha256=";

    private final ChannelSettings settings;

    public SignatureVerifier(ChannelSettings settings) {
        this.settings = settings;
    }

    /**
     * The tenants whose App Secret signed this body (tenant ids, lower case). Empty when the header is missing or malformed, or
     * no tenant's secret matches. Every tenant is tried, none is skipped once one matches: two tenants may share a Meta app.
     */
    public Set<String> tenantsSigned(byte[] rawBody, String header) {
        Set<String> signed = new LinkedHashSet<>();
        if (header == null || !header.startsWith(PREFIX) || rawBody == null) {
            return signed;
        }
        for (Map.Entry<String, String> tenant : settings.appSecrets().entrySet()) {
            if (matches(tenant.getValue(), rawBody, header)) {
                signed.add(tenant.getKey());
            }
        }
        return signed;
    }

    private static boolean matches(String secret, byte[] rawBody, String header) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = PREFIX + HexFormat.of().formatHex(mac.doFinal(rawBody));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), header.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /**
     * Constant-time check of the hub.verify_token against every tenant's token. The handshake only echoes a challenge, so
     * any tenant's token is accepted. A tenant with no token never matches, so a blank token never passes.
     */
    public boolean verifyTokenMatches(String given) {
        if (given == null) {
            return false;
        }
        boolean match = false;
        for (String expected : settings.verifyTokens().values()) {
            match |= MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
        }
        return match;
    }
}
