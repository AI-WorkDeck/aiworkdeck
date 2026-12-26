// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.own;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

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

    private final Object replaceLock = new Object();
    private volatile Map<String, Account> accounts = Map.of();
    private volatile boolean received;
    private final AtomicLong changeVersion = new AtomicLong(0);
    private final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<String>> providerChangeListeners = new CopyOnWriteArrayList<>();

    public void replaceAll(Map<String, Account> next) {
        Map<String, Account> incoming = next == null ? Map.of() : Map.copyOf(next);
        synchronized (replaceLock) {
            Set<String> changedProviders = diffProviders(this.accounts, incoming);
            if (changedProviders.isEmpty()) {
                this.accounts = incoming;
                this.received = true;
                return;
            }
            // Revoke BEFORE publishing new credentials so an old permit can never be consumed after the new
            // state is visible, then publish, then revoke again to catch any permit issued during the transition.
            notifyChanged(changedProviders);
            this.accounts = incoming;
            this.received = true;
            changeVersion.incrementAndGet();
            notifyChanged(changedProviders);
        }
    }

    public void addChangeListener(Runnable listener) {
        if (listener != null) {
            changeListeners.add(listener);
        }
    }

    /** Subscribes to per-provider credential, base-URL, or removal changes (never passes secrets). */
    public void addProviderChangeListener(Consumer<String> listener) {
        if (listener != null) {
            providerChangeListeners.add(listener);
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

    private void notifyChanged(Set<String> changedProviders) {
        for (String provider : changedProviders) {
            for (Consumer<String> listener : providerChangeListeners) {
                listener.accept(provider);
            }
        }
        for (Runnable listener : changeListeners) {
            listener.run();
        }
    }

    private static Set<String> diffProviders(Map<String, Account> prev, Map<String, Account> next) {
        Set<String> changed = new LinkedHashSet<>();
        for (Map.Entry<String, Account> entry : prev.entrySet()) {
            String provider = entry.getKey();
            if (!next.containsKey(provider) || !sameAccount(entry.getValue(), next.get(provider))) {
                changed.add(provider);
            }
        }
        for (String provider : next.keySet()) {
            if (!prev.containsKey(provider)) {
                changed.add(provider);
            }
        }
        return changed;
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
