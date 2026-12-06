// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本会话里 deadline_compute 真正算出过的到期日（dev-board#1985）。task_create / task_update 以
 * dateBasis=COMPUTED 落日历时，日期必须是这里登记过的某一个——模型自己「算」的、按猜的年份写的、
 * 或者拿交付日给「验收后 3 日付款」顶位置的日期，都不在这里，于是建不进日历。
 *
 * <p>只在内存里按会话保存，最多保留最近 {@value #MAX_CONVERSATIONS} 个会话（重启即清空，重启后先重算一遍即可）。
 */
final class ComputedDeadlines {

    static final int MAX_CONVERSATIONS = 500;

    private static final Map<String, Set<LocalDate>> BY_CONVERSATION = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Set<LocalDate>> eldest) {
                    return size() > MAX_CONVERSATIONS;
                }
            });

    private ComputedDeadlines() {
    }

    static void record(String conversationId, LocalDate dueDate) {
        if (conversationId == null || conversationId.isBlank() || dueDate == null) return;
        BY_CONVERSATION.computeIfAbsent(conversationId, k -> ConcurrentHashMap.newKeySet()).add(dueDate);
    }

    static boolean wasComputed(String conversationId, LocalDate dueDate) {
        if (conversationId == null || dueDate == null) return false;
        Set<LocalDate> dates = BY_CONVERSATION.get(conversationId);
        return dates != null && dates.contains(dueDate);
    }

    /** 仅测试用。 */
    static void clearForTest() {
        BY_CONVERSATION.clear();
    }
}
