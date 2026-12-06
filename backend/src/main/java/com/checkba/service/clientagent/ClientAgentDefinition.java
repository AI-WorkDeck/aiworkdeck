// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import java.util.*;

/**
 * What a lawyer told the client Q&A agent builder (dev-board#1896): the answers to the builder's interview.
 * The same record is the desktop draft, the test-chat input and the definition published to the case server.
 */
public record ClientAgentDefinition(String name, String greeting, String audience, String scope,
                                    String escalate, String tone, String lawyerName, List<String> folders) {

    public static final int MAX_FOLDERS = 50;

    /** Trimmed, length-capped copy; blank fields stay empty strings. Unknown keys are ignored. */
    public static ClientAgentDefinition from(Map<String, ?> raw) {
        Map<String, ?> m = raw == null ? Map.of() : raw;
        List<String> folders = new ArrayList<>();
        if (m.get("folders") instanceof Collection<?> list) {
            for (Object o : list) {
                if (!(o instanceof String s)) continue;
                String f = trimSlashes(s.trim().replace('\\', '/'));
                if (!folders.contains(f) && folders.size() < MAX_FOLDERS && f.length() <= 300) folders.add(f);
            }
        }
        return new ClientAgentDefinition(text(m, "name", 40), text(m, "greeting", 500), text(m, "audience", 1000),
                text(m, "scope", 2000), text(m, "escalate", 2000), text(m, "tone", 300), text(m, "lawyerName", 60), List.copyOf(folders));
    }

    /** Leading and trailing '/' removed without a regex (user input; CodeQL polynomial-redos). */
    static String trimSlashes(String s) {
        int start = 0, end = s.length();
        while (start < end && s.charAt(start) == '/') start++;
        while (end > start && s.charAt(end - 1) == '/') end--;
        return s.substring(start, end);
    }

    private static String text(Map<String, ?> m, String key, int max) {
        Object v = m.get(key);
        String s = v instanceof String str ? str.trim() : "";
        return s.length() > max ? s.substring(0, max) : s;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name); out.put("greeting", greeting); out.put("audience", audience); out.put("scope", scope);
        out.put("escalate", escalate); out.put("tone", tone); out.put("lawyerName", lawyerName); out.put("folders", folders);
        return out;
    }

    /** The name shown to clients; never empty. */
    public String displayName() {
        return name == null || name.isBlank() ? com.checkba.service.LangText.of("AI 问答助手", "AI Q&A Assistant") : name;
    }

    /** How answers refer to the lawyer; never empty. */
    public String lawyerLabel() {
        return lawyerName == null || lawyerName.isBlank() ? com.checkba.service.LangText.of("律师", "your lawyer") : lawyerName;
    }
}
