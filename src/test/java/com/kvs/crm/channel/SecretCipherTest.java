package com.kvs.crm.channel;

import com.kvs.crm.channel.service.SecretCipher;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    private static final String KEY_A = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final String KEY_B = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));

    private final SecretCipher cipher = new SecretCipher(KEY_A);

    @Test
    void roundTripRestoresTheValueAndHidesIt() {
        String stored = cipher.encrypt("sentinel-app-secret");
        assertThat(stored).startsWith("v1:").doesNotContain("sentinel-app-secret");
        assertThat(cipher.decrypt(stored)).isEqualTo("sentinel-app-secret");
    }

    @Test
    void sameValueEncryptsDifferently() {
        assertThat(cipher.encrypt("same")).isNotEqualTo(cipher.encrypt("same"));
    }

    @Test
    void aChangedByteFailsInsteadOfGivingAnotherSecret() {
        String[] parts = cipher.encrypt("sentinel-app-secret").split(":");
        byte[] sealed = Base64.getDecoder().decode(parts[2]);
        sealed[0] ^= 1;
        String tampered = parts[0] + ":" + parts[1] + ":" + Base64.getEncoder().encodeToString(sealed);
        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aDifferentKeyCannotRead() {
        String stored = cipher.encrypt("sentinel-app-secret");
        assertThatThrownBy(() -> new SecretCipher(KEY_B).decrypt(stored)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aBlankKeyIsNotReadyAndCannotEncrypt() {
        SecretCipher none = new SecretCipher("");
        assertThat(none.ready()).isFalse();
        assertThatThrownBy(() -> none.encrypt("x")).isInstanceOf(IllegalStateException.class).hasMessageContaining("CRM_ENCRYPTION_KEY");
        assertThat(cipher.ready()).isTrue();
    }

    @Test
    void aKeyThatIsNotThirtyTwoBytesStopsStartUp() {
        String shortKey = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new SecretCipher(shortKey)).isInstanceOf(IllegalStateException.class).hasMessageContaining("32 bytes");
        assertThatThrownBy(() -> new SecretCipher("not base64!!")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anUnknownFormatIsRefused() {
        assertThatThrownBy(() -> cipher.decrypt("plain-text-value")).isInstanceOf(IllegalArgumentException.class);
    }
}
