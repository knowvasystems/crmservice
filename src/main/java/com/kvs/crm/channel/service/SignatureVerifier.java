package com.kvs.crm.channel.service;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Checks Meta's X-Hub-Signature-256 over the raw request body. Fails closed when the app secret is blank. */
@Component
public class SignatureVerifier {

    private static final String PREFIX = "sha256=";

    private final WhatsAppProperties properties;

    public SignatureVerifier(WhatsAppProperties properties) {
        this.properties = properties;
    }

    public boolean isValid(byte[] rawBody, String header) {
        String secret = properties.appSecret();
        if (secret.isBlank() || header == null || !header.startsWith(PREFIX) || rawBody == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = PREFIX + HexFormat.of().formatHex(mac.doFinal(rawBody));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), header.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /** Constant-time check of the hub.verify_token. A blank configured token never matches. */
    public boolean verifyTokenMatches(String given) {
        String expected = properties.verifyToken();
        if (expected.isBlank() || given == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }
}
