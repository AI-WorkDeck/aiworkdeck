// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import java.util.function.LongSupplier;

/**
 * 最小间隔限速器：公开 API 的礼仪底线（CourtListener 默认配额 5 次/分钟、
 * SEC EDGAR 公平访问上限 10 次/秒），调用方在每次真实请求前 acquire()。
 * Ticker/Sleeper 可注入，单测用假时钟验证间隔而不真睡。
 */
public final class RateLimiter {

    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final long minIntervalNanos;
    private final LongSupplier ticker;
    private final Sleeper sleeper;
    private long nextAllowedNanos = Long.MIN_VALUE;

    public RateLimiter(long minIntervalMillis) {
        this(minIntervalMillis, System::nanoTime, Thread::sleep);
    }

    public RateLimiter(long minIntervalMillis, LongSupplier ticker, Sleeper sleeper) {
        this.minIntervalNanos = minIntervalMillis * 1_000_000L;
        this.ticker = ticker;
        this.sleeper = sleeper;
    }

    public synchronized void acquire() {
        long now = ticker.getAsLong();
        long start = Math.max(now, nextAllowedNanos);
        if (start > now) {
            try {
                sleeper.sleep((start - now) / 1_000_000L + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        nextAllowedNanos = start + minIntervalNanos;
    }
}
