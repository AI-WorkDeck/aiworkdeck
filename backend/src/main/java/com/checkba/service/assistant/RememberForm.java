// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 对话里存助理记忆只有一种写法：律师的消息以「记住：」/ "Remember:" 开头，冒号后那一行由程序照原字存。 */
public final class RememberForm {
    private RememberForm() {}

    private static final Pattern FORM = Pattern.compile("(?:请|please\\s{1,3})?(?:记住|remember)[：:](.*)", Pattern.CASE_INSENSITIVE);
    private static final List<String> CLAIMS = List.of("已记住", "记住了", "已记下", "记下了", "已存入记忆", "已存进记忆", "我会记住",
            "i'll remember", "i will remember", "i've remembered", "i have remembered", "saved to memory", "added to memory",
            "i've noted that", "noted for future");
    private static final int ENDS = 400;

    /** 要存的话；不是这种写法、或冒号后面没有字，为空串。 */
    public static String words(String message) {
        if (message == null) return "";
        String line = message.stripLeading().lines().findFirst().orElse("");
        Matcher m = FORM.matcher(line);
        if (!m.matches()) return "";
        String words = m.group(1).strip();
        return words.length() <= AssistantService.MAX_MEMORY ? words : words.substring(0, AssistantService.MAX_MEMORY).strip();
    }

    /** 回答的开头或结尾是不是说了已经记住。 */
    public static boolean claimed(String answer) {
        String a = answer.length() <= 2 * ENDS ? answer : answer.substring(0, ENDS) + "\n" + answer.substring(answer.length() - ENDS);
        String text = a.replace('’', '\'').toLowerCase(Locale.ROOT);
        return CLAIMS.stream().anyMatch(text::contains);
    }
}
