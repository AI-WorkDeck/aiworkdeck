// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * "Create it if it is missing" when several requests can be the first one (dev-board#2651).
 *
 * <p>Two requests both find nothing and both insert; the unique constraint refuses the second. Catching that inside the
 * same transaction does not help: the transaction is already broken and fails at commit. So the whole step runs again in
 * a fresh transaction, where it finds the record of the first request.
 */
public final class FirstCreate {

    /** One step can create several records (a space, then its index), and each can be lost to another request once. */
    static final int ATTEMPTS = 6;

    private FirstCreate() {}

    /** Joins a running transaction without retrying: only its owner can start it again. */
    public static <T> T run(TransactionTemplate transactions, Supplier<T> work) {
        boolean joins = TransactionSynchronizationManager.isActualTransactionActive();
        for (int attempt = 1; ; attempt++) {
            try {
                return transactions.execute(status -> work.get());
            } catch (DataIntegrityViolationException | UnexpectedRollbackException | PessimisticLockingFailureException | Restart e) {
                // The last one: the database can also end such a race by breaking a deadlock
                if (joins || attempt >= ATTEMPTS) throw e;
            }
        }
    }

    /**
     * The plan the step made before its first lock no longer holds (dev-board#2701 review round 8, R8-1): continuing would
     * take another lock out of order, so the whole step starts again in a fresh transaction and plans from what it finds.
     */
    public static final class Restart extends RuntimeException {
        public Restart() {
            super(LangText.of("记忆空间刚刚被改动，请重试", "The memory space has just changed; please try again"));
        }
    }
}
