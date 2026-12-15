// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.pack;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * dev-board#2416: work currently running on a component's local service (OCR, speech synthesis, transcription).
 * {@code GET /api/packs/{id}/in-use} reports it; the desktop does not restart a service onto an upgraded pack while
 * it is in use. Usage: {@code try (var w = PackWork.start("kokoro-runtime")) { ... }}.
 */
public final class PackWork implements AutoCloseable {
    private static final Map<String, AtomicInteger> ACTIVE = new ConcurrentHashMap<>();
    private final AtomicInteger counter;
    private boolean closed;

    private PackWork(AtomicInteger counter) { this.counter = counter; }

    public static PackWork start(String packId) {
        AtomicInteger c = ACTIVE.computeIfAbsent(packId, k -> new AtomicInteger());
        c.incrementAndGet();
        return new PackWork(c);
    }

    public static boolean inUse(String packId) {
        AtomicInteger c = ACTIVE.get(packId);
        return c != null && c.get() > 0;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        counter.decrementAndGet();
    }
}
