// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.own;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The user's own AI accounts, in memory only. The desktop shell keeps them encrypted on this computer and hands them
 * over after every backend start (desktop/main/own-ai/accounts.js). Never write them to the database, a log or a
 * settings response. Empty in server mode.
 */
@Component
public class OwnAiAccounts {

    /** baseUrl is set for the {@code custom} provider only; the named providers have fixed addresses. */
    public record Account(String apiKey, String baseUrl) {
        @Override public String toString() { return "Account[redacted]"; }
    }

    private volatile Map<String, Account> accounts = Map.of();
    private volatile boolean received;
    private final AtomicLong changeVersion = new AtomicLong(0);
    private final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    public void replaceAll(Map<String, Account> next) {
        Map<String, Account> incoming = next == null ? Map.of() : Map.copyOf(next);
        boolean changed;
        synchronized (this) {
            changed = !accountsEqual(this.accounts, incoming);
            this.accounts = incoming;
            this.received = true;
        }
        if (changed) {
            changeVersion.incrementAndGet();
            for (Runnable listener : changeListeners) {
                listener.run();
            }
        }
    }

    public void addChangeListener(Runnable listener) {
        if (listener != null) {
            changeListeners.add(listener);
        }
    }

    /** Monotonically increases only when credentials, base URLs, or the set of providers actually change. */
    public long changeVersion() {
        return changeVersion.get();
    }

    public Optional<Account> find(String provider) {
        return Optional.ofNullable(accounts.get(provider));
    }

    /** False until the desktop shell has reported in: "not here yet" is different from "never registered". */
    public boolean received() { return received; }

    private static boolean accountsEqual(Map<String, Account> a, Map<String, Account> b) {
        if (a.size() != b.size()) return false;
        for (Map.Entry<String, Account> entry : a.entrySet()) {
            if (!b.containsKey(entry.getKey())) return false;
            if (!sameAccount(entry.getValue(), b.get(entry.getKey()))) return false;
        }
        return true;
    }

    private static boolean sameAccount(Account a, Account b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return Objects.equals(emptyIfNull(a.apiKey()), emptyIfNull(b.apiKey()))
                && Objects.equals(emptyIfNull(a.baseUrl()), emptyIfNull(b.baseUrl()));
    }

    private static String emptyIfNull(String s) {
        return s == null ? "" : s;
    }
}
