// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** User-visible account-closure messages in the 20 app languages, from {@code i18n/account-closure.json} (dev-board#2701). */
public final class AccountClosureText {
    private AccountClosureText() {}

    private static final Map<String, Map<String, String>> MESSAGES = load();

    private static Map<String, Map<String, String>> load() {
        try (var input = AccountClosureText.class.getResourceAsStream("/i18n/account-closure.json")) {
            if (input == null) throw new IllegalStateException("Account closure messages missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    public static String get(String token, Map<String, String> vars) {
        var values = MESSAGES.get(token);
        if (values == null) throw new IllegalArgumentException("Unknown account closure message token: " + token);
        String text = LangText.of(values);
        for (var v : vars.entrySet()) text = text.replace("{" + v.getKey() + "}", v.getValue());
        return text;
    }
}
