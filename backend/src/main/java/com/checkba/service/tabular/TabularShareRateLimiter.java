// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.service.FailedAttemptLimiter;
import com.checkba.service.LangText;
import com.checkba.service.ReservedAttempt;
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
    private final FailedAttemptLimiter passcodeAttempts;
    private final Map<String, WindowBucket> ipRequests = new ConcurrentHashMap<>();

    @Autowired
    public TabularShareRateLimiter() {
        this(System::currentTimeMillis);
    }

    public TabularShareRateLimiter(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
        this.passcodeAttempts = new FailedAttemptLimiter(MAX_PASSCODE_FAILURES, PASSCODE_FAILURE_WINDOW,
                PASSCODE_LOCKOUT, nowMillis);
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
                throw tooFrequent();
            }
        }
    }

    /** Rejects requests before the share is looked up if the (IP, tokenHash) pair is currently locked out. */
    public void checkPasscodeLock(String ip, String tokenHash) {
        if (passcodeAttempts.isLocked(passcodeKey(ip, tokenHash))) throw lockedOut();
    }

    /** Takes one attempt before the passcode is compared; the caller settles it with the result. */
    public ReservedAttempt reservePasscodeAttempt(String ip, String tokenHash) {
        return passcodeAttempts.reserve(passcodeKey(ip, tokenHash), null,
                TabularShareRateLimiter::lockedOut, TabularShareRateLimiter::tooFrequent);
    }

    private static TabularShareException lockedOut() {
        return TabularShareException.tooManyRequests("RATE_LIMITED",
                LangText.of("密码尝试次数过多，请 10 分钟后再试",
                        "Too many incorrect passcode attempts. Please try again in 10 minutes."));
    }

    private static TabularShareException tooFrequent() {
        return TabularShareException.tooManyRequests("RATE_LIMITED",
                LangText.of("访问过于频繁，请稍后再试", "Too many requests. Please try again shortly."));
    }

    private static String passcodeKey(String ip, String tokenHash) {
        return safe(ip) + "|" + safe(tokenHash);
    }

    private static String safe(String s) {
        return s == null || s.isBlank() ? "unknown" : s.trim();
    }

    private void purgeIfNeeded() {
        long now = nowMillis.getAsLong();
        if (ipRequests.size() > PURGE_THRESHOLD) {
            ipRequests.entrySet().removeIf(e -> {
                WindowBucket b = e.getValue();
                synchronized (b) {
                    return (now - b.windowStart) > IP_WINDOW.toMillis();
                }
            });
        }
    }

    private static final class WindowBucket {
        long windowStart;
        int count;

        WindowBucket(long windowStart) {
            this.windowStart = windowStart;
        }
    }
}
