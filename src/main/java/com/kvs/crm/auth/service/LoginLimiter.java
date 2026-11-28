package com.kvs.crm.auth.service;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stops password guessing: after five wrong passwords for one email within 15 minutes, further attempts are refused until
 * the window passes. Kept in memory, which is right for one replica; the platform moves this to shared storage.
 */
@Component
public class LoginLimiter {

    public static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();

    public boolean isLocked(String key, Instant now) {
        Deque<Instant> recent = recent(key, now);
        return recent.size() >= MAX_FAILURES;
    }

    public void recordFailure(String key, Instant now) {
        Deque<Instant> recent = recent(key, now);
        synchronized (recent) {
            recent.addLast(now);
        }
    }

    public void clear(String key) {
        failures.remove(key);
    }

    private Deque<Instant> recent(String key, Instant now) {
        Deque<Instant> queue = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (queue) {
            Instant cutoff = now.minus(WINDOW);
            while (!queue.isEmpty() && queue.peekFirst().isBefore(cutoff)) {
                queue.pollFirst();
            }
        }
        return queue;
    }
}
