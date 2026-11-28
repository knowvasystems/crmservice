package com.kvs.crm;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/** A fixed clock for tests that depend on business hours: Monday 7 Dec 2026, 11:00 IST, inside the shift */
@TestConfiguration
public class TestClockConfig {

    public static final Instant MONDAY_11_IST = Instant.parse("2026-12-07T05:30:00Z");

    @Bean
    @Primary
    public Clock testClock() {
        return Clock.fixed(MONDAY_11_IST, ZoneOffset.UTC);
    }
}
