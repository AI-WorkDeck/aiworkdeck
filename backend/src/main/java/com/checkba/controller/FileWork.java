// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Requests that write many files, whatever the project; read by {@link DesktopHealthController#fileWork()}.
 * Counted in the controllers, around the transaction, so that the final commit is covered too.
 */
final class FileWork {
    private static final AtomicInteger RUNNING = new AtomicInteger();

    private FileWork() { }

    static <T> T run(Supplier<T> work) {
        RUNNING.incrementAndGet();
        try {
            return work.get();
        } finally {
            RUNNING.decrementAndGet();
        }
    }

    static boolean isRunning() { return RUNNING.get() > 0; }
}
