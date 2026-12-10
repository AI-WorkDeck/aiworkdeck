// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Patrol 1204-0720: the Plugins panel search matched only the UI-language text, so a lawyer with an
 * English UI who knows a skill as 「离婚协议书起草」 found nothing (and the reverse in a Chinese UI).
 * The list views localise {@code name}/{@code description} in place, so the panel gets every language
 * the entry carries here, captured before localisation: the base fields plus each {@code i18n} overlay.
 * Search only; never displayed.
 */
public final class MarketSearchTerms {

    private static final List<String> FIELDS = List.of("name", "description", "triggers");

    private MarketSearchTerms() {
    }

    /** Distinct non-blank terms from {@code base} (strings or string lists) and every {@code i18n} overlay. */
    public static List<String> of(Map<String, Object> i18n, Object... base) {
        Set<String> out = new LinkedHashSet<>();
        for (Object value : base) {
            add(out, value);
        }
        if (i18n != null) {
            for (Object overlay : i18n.values()) {
                if (overlay instanceof Map<?, ?> map) {
                    for (String field : FIELDS) {
                        add(out, map.get(field));
                    }
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static void add(Set<String> out, Object value) {
        if (value instanceof String s) {
            if (!s.isBlank()) out.add(s.strip());
        } else if (value instanceof Collection<?> items) {
            for (Object item : items) {
                add(out, item);
            }
        }
    }
}
