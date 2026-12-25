// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.sensitive;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** User-visible redaction notices in the 20 app languages, from {@code i18n/redaction.json} (dev-board#2803). */
public final class RedactionText {
    private RedactionText() {}

    private static final Map<String, Map<String, String>> MESSAGES = load();

    private static Map<String, Map<String, String>> load() {
        try (var input = RedactionText.class.getResourceAsStream("/i18n/redaction.json")) {
            if (input == null) throw new IllegalStateException("Redaction notices missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    public static String get(String token) {
        var values = MESSAGES.get(token);
        if (values == null) throw new IllegalArgumentException("Unknown redaction notice token: " + token);
        return LangText.of(values);
    }
}
