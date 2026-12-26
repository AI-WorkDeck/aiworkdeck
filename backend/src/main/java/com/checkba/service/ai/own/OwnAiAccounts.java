// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.own;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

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

    public void replaceAll(Map<String, Account> next) {
        accounts = Map.copyOf(next);
        received = true;
    }

    public Optional<Account> find(String provider) {
        return Optional.ofNullable(accounts.get(provider));
    }

    /** False until the desktop shell has reported in: "not here yet" is different from "never registered". */
    public boolean received() { return received; }
}
