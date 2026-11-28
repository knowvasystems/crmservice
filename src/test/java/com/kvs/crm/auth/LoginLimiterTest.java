package com.kvs.crm.auth;

import com.kvs.crm.auth.service.LoginLimiter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class LoginLimiterTest {

    private static final Instant T0 = Instant.parse("2026-12-07T05:30:00Z");

    @Test
    void fiveFailuresLockTheEmailForFifteenMinutes() {
        LoginLimiter limiter = new LoginLimiter();
        for (int i = 0; i < LoginLimiter.MAX_FAILURES; i++) {
            assertThat(limiter.isLocked("a@x", T0)).isFalse();
            limiter.recordFailure("a@x", T0);
        }
        assertThat(limiter.isLocked("a@x", T0.plus(Duration.ofMinutes(14)))).isTrue();
        assertThat(limiter.isLocked("a@x", T0.plus(Duration.ofMinutes(16)))).isFalse();
    }

    @Test
    void aSuccessClearsTheCount() {
        LoginLimiter limiter = new LoginLimiter();
        for (int i = 0; i < LoginLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("b@x", T0);
        }
        limiter.clear("b@x");
        assertThat(limiter.isLocked("b@x", T0)).isFalse();
    }

    @Test
    void otherEmailsAreNotAffected() {
        LoginLimiter limiter = new LoginLimiter();
        for (int i = 0; i < LoginLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("c@x", T0);
        }
        assertThat(limiter.isLocked("d@x", T0)).isFalse();
    }
}
