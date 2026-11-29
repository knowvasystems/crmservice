package com.kvs.crm.channel.service;

import com.kvs.crm.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Limits how often one admin can change or test the channel settings: ten a minute. Kept in memory, which is right for
 * one replica, as in the login limiter.
 */
@Component
public class SettingsRateLimiter {

    static final int MAX_PER_MINUTE = 10;
    static final Duration WINDOW = Duration.ofMinutes(1);

    private final Clock clock;
    private final Map<UUID, Deque<Instant>> recent = new ConcurrentHashMap<>();

    public SettingsRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Counts one change or test by this admin, and refuses it when the minute's limit is used up. */
    public void check(UUID admin) {
        Instant now = clock.instant();
        Deque<Instant> times = recent.computeIfAbsent(admin, k -> new ArrayDeque<>());
        synchronized (times) {
            Instant cutoff = now.minus(WINDOW);
            while (!times.isEmpty() && times.peekFirst().isBefore(cutoff)) {
                times.pollFirst();
            }
            if (times.size() >= MAX_PER_MINUTE) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests",
                        "Too many changes in a minute. Wait a minute and try again.");
            }
            times.addLast(now);
        }
    }

    public void reset() {
        recent.clear();
    }
}
