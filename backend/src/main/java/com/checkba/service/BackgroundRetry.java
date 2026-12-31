// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.util.concurrent.ThreadLocalRandom;

/**
 * When a scheduled background send may be tried again after a failed round (dev-board#3198). Each failed round in a
 * row doubles the wait up to a cap, and every wait is spread between half and one and a half times its length, so
 * that computers do not all send at once when a server is back. What a user asks for does not go through here.
 */
public final class BackgroundRetry {

    private final long firstMs;
    private final long maxMs;
    private int failures;
    private long notBefore;

    public BackgroundRetry(long firstMs, long maxMs) {
        this.firstMs = firstMs;
        this.maxMs = maxMs;
    }

    public synchronized boolean due() {
        return System.currentTimeMillis() >= notBefore;
    }

    public synchronized void done(boolean ok) {
        failures = ok ? 0 : failures + 1;
        notBefore = ok ? 0 : System.currentTimeMillis() + spread(wait(failures));
    }

    /** Milliseconds after this many failed rounds in a row, before spreading. */
    long wait(int failed) {
        return Math.min(maxMs, firstMs << Math.min(Math.max(failed - 1, 0), 20));
    }

    public static long spread(long ms) {
        return (long) (ms * ThreadLocalRandom.current().nextDouble(0.5, 1.5));
    }
}
