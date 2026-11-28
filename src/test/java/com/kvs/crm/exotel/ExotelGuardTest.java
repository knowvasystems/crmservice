package com.kvs.crm.exotel;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExotelGuardTest {

    @Test
    void theRightSecretIsAllowedAndAnyOtherIsRefused() {
        ExotelGuard guard = new ExotelGuard(new ExotelProperties("long-random-secret"));
        assertThat(guard.allowed("long-random-secret")).isTrue();
        assertThat(guard.allowed("long-random-secre")).isFalse();
        assertThat(guard.allowed(null)).isFalse();
    }

    @Test
    void aBlankSecretRefusesEverything() {
        ExotelGuard guard = new ExotelGuard(new ExotelProperties(""));
        assertThat(guard.allowed("")).isFalse();
        assertThat(guard.allowed("anything")).isFalse();
    }
}
