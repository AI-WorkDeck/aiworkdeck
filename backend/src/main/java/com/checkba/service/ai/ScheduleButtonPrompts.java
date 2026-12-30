// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会议页「提取待办」按钮的提示词（dev-board#2895）：用户点了按钮，就是要求建事项，不再出确认卡。
 *
 * <p>怎么认：提示词是服务端拼的，发给前端之前在这里按用户记下整段；随后这个用户发来的消息与它逐字相同（只容空白差别）
 * 才算。提示词里有会议编号等内容，用户打字或文件里的文字碰不巧能一字不差，也没有可以照抄的标记。
 * 只在内存里留一小时：重启或过期后再发同一段，结果是出确认卡，不会多写。
 */
public final class ScheduleButtonPrompts {

    private static final long KEEP_MILLIS = 60 * 60 * 1000L;
    private static final int MAX_KEPT = 200;

    private static final Map<String, Long> ISSUED = new LinkedHashMap<>();

    private ScheduleButtonPrompts() {}

    /** 记下并原样返回。 */
    public static synchronized String issue(Long userId, String prompt) {
        if (userId == null || prompt == null || prompt.isBlank()) return prompt;
        long now = System.currentTimeMillis();
        ISSUED.values().removeIf(at -> now - at > KEEP_MILLIS);
        ISSUED.remove(key(userId, prompt));
        ISSUED.put(key(userId, prompt), now);
        for (Iterator<String> it = ISSUED.keySet().iterator(); ISSUED.size() > MAX_KEPT; ) {
            it.next();
            it.remove();
        }
        return prompt;
    }

    static synchronized boolean issued(Long userId, String message) {
        if (userId == null || message == null) return false;
        Long at = ISSUED.get(key(userId, message));
        return at != null && System.currentTimeMillis() - at <= KEEP_MILLIS;
    }

    private static String key(Long userId, String prompt) {
        return userId + "|" + prompt.strip().replaceAll("\\s+", " ");
    }
}
