// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** 远程访问给用户看的话，20 个语种，取自 {@code i18n/remote-access.json}（dev-board#1918）。键就是失败的 kind。 */
final class RemoteAccessText {
    private RemoteAccessText() {}

    private static final Map<String, Map<String, String>> MESSAGES = load();

    private static Map<String, Map<String, String>> load() {
        try (var input = RemoteAccessText.class.getResourceAsStream("/i18n/remote-access.json")) {
            if (input == null) throw new IllegalStateException("Remote access messages missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    static boolean has(String kind) {
        return kind != null && MESSAGES.containsKey(kind);
    }

    static String get(String kind) {
        var values = MESSAGES.get(kind);
        if (values == null) throw new IllegalArgumentException("Unknown remote access message: " + kind);
        return LangText.of(values);
    }
}
