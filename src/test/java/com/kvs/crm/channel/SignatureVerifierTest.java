package com.kvs.crm.channel;

import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.SignatureVerifier;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SignatureVerifierTest {

    private static final String SECRET = "unit-test-app-secret";

    /** Settings with the given values, as the service sees them after the database or the environment is read */
    private static ChannelSettings settings(String appSecret, String verifyToken) {
        ChannelSettings settings = mock(ChannelSettings.class);
        when(settings.appSecret()).thenReturn(appSecret);
        when(settings.verifyToken()).thenReturn(verifyToken);
        return settings;
    }

    private final SignatureVerifier verifier = new SignatureVerifier(settings(SECRET, "unit-verify"));

    /** The signature computed here, independently of the code under test, from the exact bytes given */
    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void validSignatureOverRawBytesIsAccepted() throws Exception {
        // Non-ASCII text plus a unicode escape written as JSON (backslash-u-0041): re-serialising would change these bytes
        String json = "{\"text\":\"नमस्ते \\\\u0041\",\"from\":\"919900000001\"}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.isValid(body, sign(SECRET, body))).isTrue();
    }

    @Test
    void signatureOverDifferentBytesIsRejected() throws Exception {
        byte[] signed = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] received = "{\"a\": 1}".getBytes(StandardCharsets.UTF_8); // same JSON, different bytes
        assertThat(verifier.isValid(received, sign(SECRET, signed))).isFalse();
    }

    @Test
    void wrongSecretIsRejected() throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.isValid(body, sign("another-secret", body))).isFalse();
    }

    @Test
    void missingOrMalformedHeaderIsRejected() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.isValid(body, null)).isFalse();
        assertThat(verifier.isValid(body, "")).isFalse();
        assertThat(verifier.isValid(body, "md5=abcdef")).isFalse();
    }

    @Test
    void blankAppSecretRejectsEverything() throws Exception {
        SignatureVerifier unconfigured = new SignatureVerifier(settings("", ""));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        // Even a well-formed header is refused: blank means not configured
        assertThat(unconfigured.isValid(body, "sha256=" + "0".repeat(64))).isFalse();
        assertThat(unconfigured.isValid(body, null)).isFalse();
    }

    @Test
    void verifyTokenMatchesOnlyWhenConfiguredAndEqual() {
        assertThat(verifier.verifyTokenMatches("unit-verify")).isTrue();
        assertThat(verifier.verifyTokenMatches("unit-verif")).isFalse();
        assertThat(verifier.verifyTokenMatches(null)).isFalse();

        SignatureVerifier unconfigured = new SignatureVerifier(settings("x", ""));
        assertThat(unconfigured.verifyTokenMatches("")).isFalse(); // blank == blank must not pass
    }
}
