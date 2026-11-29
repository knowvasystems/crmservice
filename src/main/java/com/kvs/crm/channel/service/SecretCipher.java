package com.kvs.crm.channel.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts channel secrets at rest with AES-256-GCM. The key is CRM_ENCRYPTION_KEY (Base64 of 32 bytes), read from the
 * environment only. A stored value is {@code v1:<iv>:<ciphertext+tag>}, both parts Base64. The GCM tag means a changed
 * byte fails to decrypt instead of giving a different secret.
 *
 * <p>A key that is set but malformed stops the service at start-up. A missing key is allowed: the service still runs on
 * its environment values, but nothing can be saved or read from the database.
 */
@Component
public class SecretCipher {

    static final String PREFIX = "v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public SecretCipher(@Value("${crm.encryption-key:}") String base64Key) {
        this.key = parse(base64Key);
    }

    /** True when a key is configured. */
    public boolean ready() {
        return key != null;
    }

    public String encrypt(String plain) {
        requireReady();
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder enc = Base64.getEncoder();
            return PREFIX + ":" + enc.encodeToString(iv) + ":" + enc.encodeToString(sealed);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    public String decrypt(String stored) {
        requireReady();
        String[] parts = stored == null ? new String[0] : stored.split(":", -1);
        if (parts.length != 3 || !PREFIX.equals(parts[0])) {
            throw new IllegalArgumentException("Unrecognised encrypted value");
        }
        try {
            Base64.Decoder dec = Base64.getDecoder();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, dec.decode(parts[1])));
            return new String(cipher.doFinal(dec.decode(parts[2])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Stored value cannot be decrypted with the current key", e);
        }
    }

    private void requireReady() {
        if (key == null) {
            throw new IllegalStateException("Encryption key is not set (CRM_ENCRYPTION_KEY)");
        }
    }

    private static SecretKeySpec parse(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("CRM_ENCRYPTION_KEY is not valid Base64");
        }
        if (raw.length != 32) {
            throw new IllegalStateException("CRM_ENCRYPTION_KEY must decode to 32 bytes");
        }
        return new SecretKeySpec(raw, "AES");
    }
}
