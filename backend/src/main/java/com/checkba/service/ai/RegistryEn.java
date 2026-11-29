// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * W40: the website registry carries curated English in {@code i18n['en']} ({@code name},
 * {@code description}, {@code authorDisplayName}; skills also {@code triggers}). Outside a
 * Chinese UI the market lists prefer it; without it they keep the registry text.
 * Display only: the skill content itself stays in its own language ({@code contentLanguage}).
 */
public final class RegistryEn {

    private static final java.util.regex.Pattern HAN = java.util.regex.Pattern.compile("[\\u4e00-\\u9fff]");

    private RegistryEn() {
    }

    public static boolean active() {
        return LangText.isEnglish();
    }

    /** True when {@code text} still contains Chinese characters (a plugin's own l10n did not cover it). */
    public static boolean hasChinese(String text) {
        return text != null && HAN.matcher(text).find();
    }

    /** The en text for {@code field}, or {@code fallback} when the registry has none. */
    public static String text(Map<String, Object> i18n, String field, String fallback) {
        Object value = entry(i18n).get(field);
        return value instanceof String s && !s.isBlank() ? s : fallback;
    }

    /** The canonical Simplified text {@code i18n['zh'][field]}, or {@code fallback} when the registry has none. */
    public static String zhText(Map<String, Object> i18n, String field, String fallback) {
        Object zh = i18n == null ? null : i18n.get("zh");
        Object value = zh instanceof Map<?, ?> map ? map.get(field) : null;
        return value instanceof String s && !s.isBlank() ? s : fallback;
    }

    /** The en list for {@code field}, or {@code fallback} when the registry has none. */
    public static List<String> list(Map<String, Object> i18n, String field, List<String> fallback) {
        Object value = entry(i18n).get(field);
        if (value instanceof List<?> items && !items.isEmpty()) {
            List<String> out = new ArrayList<>(items.size());
            for (Object item : items) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
            return out;
        }
        return fallback;
    }

    private static Map<?, ?> entry(Map<String, Object> i18n) {
        Object en = i18n == null ? null : i18n.get("en");
        return en instanceof Map<?, ?> map ? map : Map.of();
    }
}
