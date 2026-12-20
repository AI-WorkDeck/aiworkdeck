// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import java.util.Map;

/**
 * 是/否两字按运行语言生成（20 种界面语言），不用模型的措辞：标题值只由 bool 决定，
 * 不会出现「是」开头、理由却是否定的格子（Phase 1 走查 B2）。
 */
final class YesNo {

    private YesNo() {
    }

    private static final Map<String, String[]> WORDS = Map.ofEntries(
            Map.entry("zh-CN", new String[]{"是", "否"}),
            Map.entry("zh-TW", new String[]{"是", "否"}),
            Map.entry("en-US", new String[]{"Yes", "No"}),
            Map.entry("ja-JP", new String[]{"はい", "いいえ"}),
            Map.entry("ko-KR", new String[]{"예", "아니요"}),
            Map.entry("th-TH", new String[]{"ใช่", "ไม่ใช่"}),
            Map.entry("ms-MY", new String[]{"Ya", "Tidak"}),
            Map.entry("id-ID", new String[]{"Ya", "Tidak"}),
            Map.entry("vi-VN", new String[]{"Có", "Không"}),
            Map.entry("fr-FR", new String[]{"Oui", "Non"}),
            Map.entry("de-DE", new String[]{"Ja", "Nein"}),
            Map.entry("es-ES", new String[]{"Sí", "No"}),
            Map.entry("pt-BR", new String[]{"Sim", "Não"}),
            Map.entry("it-IT", new String[]{"Sì", "No"}),
            Map.entry("ru-RU", new String[]{"Да", "Нет"}),
            Map.entry("el-GR", new String[]{"Ναι", "Όχι"}),
            Map.entry("tr-TR", new String[]{"Evet", "Hayır"}),
            Map.entry("nl-NL", new String[]{"Ja", "Nee"}),
            Map.entry("hi-IN", new String[]{"हाँ", "नहीं"}),
            Map.entry("ar-SA", new String[]{"نعم", "لا"}));

    static String word(boolean value, String language) {
        String resolved = wordOrNull(value, language);
        if (resolved != null) return resolved;
        String[] w = WORDS.get("en-US");
        return value ? w[0] : w[1];
    }

    /**
     * 按语言返回是/否文案；能归一化到 20 种已知语种或明确中英双语时返回对应词，
     * 其他自定义语言返回 {@code null}，由调用方优先采用模型按自定义语言生成的短词而不静默回退英文。
     */
    static String wordOrNull(boolean value, String language) {
        if (language == null || language.isBlank()) return null;
        String trimmed = language.trim();
        String[] direct = WORDS.get(trimmed);
        if (direct != null) return value ? direct[0] : direct[1];
        String norm = ExtractionColumn.normalizeOutputLanguage(trimmed);
        if (norm != null) {
            String[] w = WORDS.get(norm);
            if (w != null) return value ? w[0] : w[1];
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        boolean isBilingual = lower.contains("bilingual") || trimmed.contains("双语") || trimmed.contains("雙語");
        boolean mentionsZh = lower.contains("chinese") || lower.contains("zh") || trimmed.contains("中");
        boolean mentionsEn = lower.contains("english") || lower.contains("en") || trimmed.contains("英");
        if (isBilingual && (mentionsZh || mentionsEn)) {
            return value ? "Yes / 是" : "No / 否";
        }
        return null;
    }
}
