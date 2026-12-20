// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Dedicated rate limiter &amp; brute-force guard for public Tabular Review share endpoints (dev-board#2558).
 * Always active (not bypassed in local/test modes) with bounded memory and injectable clock for deterministic tests.
 */
@Component
public class TabularShareRateLimiter {

    public static final int MAX_PASSCODE_FAILURES = 5;
    public static final Duration PASSCODE_FAILURE_WINDOW = Duration.ofMinutes(10);
    public static final Duration PASSCODE_LOCKOUT = Duration.ofMinutes(10);

    public static final int MAX_IP_REQUESTS_PER_MINUTE = 60;
    public static final Duration IP_WINDOW = Duration.ofMinutes(1);

    private static final int PURGE_THRESHOLD = 10_000;

    private final LongSupplier nowMillis;
    private final Map<String, FailureBucket> passcodeFailures = new ConcurrentHashMap<>();
    private final Map<String, WindowBucket> ipRequests = new ConcurrentHashMap<>();

    @Autowired
    public TabularShareRateLimiter() {
        this(System::currentTimeMillis);
    }

    public TabularShareRateLimiter(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
    }

    /** General IP request throttling to deter token probing and scraping. */
    public void checkIpRate(String ip) {
        String key = safe(ip);
        purgeIfNeeded();
        long now = nowMillis.getAsLong();
        WindowBucket bucket = ipRequests.computeIfAbsent(key, k -> new WindowBucket(now));
        synchronized (bucket) {
            if (now - bucket.windowStart > IP_WINDOW.toMillis()) {
                bucket.windowStart = now;
                bucket.count = 0;
            }
            bucket.count++;
            if (bucket.count > MAX_IP_REQUESTS_PER_MINUTE) {
                throw TabularShareException.tooManyRequests("RATE_LIMITED",
                        LangText.of("访问过于频繁，请稍后再试", "Too many requests. Please try again shortly."));
            }
        }
    }

    /** Rejects requests before passcode verification if the (IP, tokenHash) pair is currently locked out. */
    public void checkPasscodeLock(String ip, String tokenHash) {
        FailureBucket state = passcodeFailures.get(passcodeKey(ip, tokenHash));
        if (state == null) return;
        long now = nowMillis.getAsLong();
        synchronized (state) {
            if (state.lockedUntil > now) {
                throw TabularShareException.tooManyRequests("RATE_LIMITED",
                        LangText.of("密码尝试次数过多，请 10 分钟后再试",
                                "Too many incorrect passcode attempts. Please try again in 10 minutes."));
            }
        }
    }

    public void recordPasscodeFailure(String ip, String tokenHash) {
        purgeIfNeeded();
        long now = nowMillis.getAsLong();
        FailureBucket state = passcodeFailures.computeIfAbsent(passcodeKey(ip, tokenHash), k -> new FailureBucket());
        synchronized (state) {
            if (now - state.lastFailureAt > PASSCODE_FAILURE_WINDOW.toMillis()) {
                state.count = 0;
            }
            state.count++;
            state.lastFailureAt = now;
            if (state.count >= MAX_PASSCODE_FAILURES) {
                state.lockedUntil = now + PASSCODE_LOCKOUT.toMillis();
                state.count = 0;
            }
        }
    }

    public void clearPasscodeFailures(String ip, String tokenHash) {
        passcodeFailures.remove(passcodeKey(ip, tokenHash));
    }

    private static String passcodeKey(String ip, String tokenHash) {
        return safe(ip) + "|" + safe(tokenHash);
    }

    private static String safe(String s) {
        return s == null || s.isBlank() ? "unknown" : s.trim();
    }

    private void purgeIfNeeded() {
        long now = nowMillis.getAsLong();
        if (passcodeFailures.size() > PURGE_THRESHOLD) {
            passcodeFailures.entrySet().removeIf(e -> {
                FailureBucket b = e.getValue();
                synchronized (b) {
                    return b.lockedUntil <= now && (now - b.lastFailureAt) > PASSCODE_FAILURE_WINDOW.toMillis();
                }
            });
        }
        if (ipRequests.size() > PURGE_THRESHOLD) {
            ipRequests.entrySet().removeIf(e -> {
                WindowBucket b = e.getValue();
                synchronized (b) {
                    return (now - b.windowStart) > IP_WINDOW.toMillis();
                }
            });
        }
    }

    private static final class FailureBucket {
        int count;
        long lastFailureAt;
        long lockedUntil;
    }

    private static final class WindowBucket {
        long windowStart;
        int count;

        WindowBucket(long windowStart) {
            this.windowStart = windowStart;
        }
    }
}
