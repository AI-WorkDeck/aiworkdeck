// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One random id per conversation, sent to OpenRouter as {@code session_id} so that the requests of one conversation reach
 * the same host and find their prompt cache there (dev-board#2989). The id is random, never derived from the user, the
 * matter or the conversation, and only kept in memory: after a restart a conversation gets a new one.
 */
final class PromptCacheSessions {
    private static final int MAX = 1000;

    private static final Map<String, String> IDS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX; }
    };

    private PromptCacheSessions() {}

    static String of(String conversationId) {
        if (conversationId == null) return null;
        synchronized (IDS) {
            return IDS.computeIfAbsent(conversationId, k -> UUID.randomUUID().toString());
        }
    }
}
