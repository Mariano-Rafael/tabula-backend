package com.tabula.tabula_backend.identity.service;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class LoginAttemptLimiter {
    private static final long WINDOW = Duration.ofMinutes(15).toMillis();
    private static final int MAX_ENTRIES = 10_000;
    private final Map<String, Attempts> attempts = new LinkedHashMap<>(256, 0.75f, true);

    private record Attempts(long start, int count) {
    }

    public synchronized void check(String email) {
        checkLimit("login:" + email, 10);
    }

    public synchronized void checkLimit(String key, int maxAttempts) {
        long now = System.currentTimeMillis();
        attempts.entrySet().removeIf(entry -> now - entry.getValue().start() >= WINDOW);
        Attempts previous = attempts.get(key);
        if (previous != null && previous.count() >= maxAttempts) {
            throw new IdentityException(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_RATE_LIMITED",
                    "Muitas tentativas. Tente novamente mais tarde.");
        }
        if (previous == null && attempts.size() >= MAX_ENTRIES) {
            Iterator<String> oldest = attempts.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
        attempts.put(key, previous == null ? new Attempts(now, 1)
                : new Attempts(previous.start(), previous.count() + 1));
    }

    public synchronized void success(String email) {
        attempts.remove("login:" + email);
    }

    public synchronized void clear(String key) {
        attempts.remove(key);
    }
}
