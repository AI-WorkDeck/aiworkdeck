// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/** Ingestion notices in all application locales. */
final class IngestionText {
    private IngestionText() {}
    private static final Map<String, Map<String, String>> MESSAGES = load();
    private static Map<String, Map<String, String>> load() {
        try (var input = IngestionText.class.getResourceAsStream("/i18n/ingestion.json")) {
            if (input == null) throw new IllegalStateException("Ingestion messages missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) { throw new ExceptionInInitializerError(failure); }
    }
    static String get(String token) { return LangText.of(MESSAGES.get(token)); }
}
