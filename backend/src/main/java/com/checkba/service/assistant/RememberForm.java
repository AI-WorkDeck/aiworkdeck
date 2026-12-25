// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 对话里存助理记忆只有一种写法：律师的消息以「记住：」/ "Remember:" 开头，冒号后那一行由程序照原字存。 */
public final class RememberForm {
    private RememberForm() {}

    private static final Pattern FORM = Pattern.compile("(?:[请請]|please\\s{1,3})?(?:[记記]住|remember)[：:](.*)", Pattern.CASE_INSENSITIVE);
    private static final List<String> CLAIMS = List.of("已记住", "记住了", "已记下", "记下了", "已存入记忆", "已存进记忆", "我会记住",
            "i'll remember", "i will remember", "i've remembered", "i have remembered", "saved to memory", "added to memory",
            "i've noted that", "noted for future");
    /** 律师这一轮要求留住点什么（不是在问），才看回答有没有声称记住。 */
    private static final List<String> ASKS = List.of("记住", "记下", "记一下", "记得", "记着", "以后", "今后", "每次",
            "記住", "記下", "記一下", "記得", "記著", "以後", "今後", "remember", "note that", "keep in mind", "from now on", "always");
    private static final List<String> QUESTION = List.of("?", "？", "吗", "嗎");
    private static final Pattern QUOTED = Pattern.compile("「[^」]{0,400}」|『[^』]{0,400}』|“[^”]{0,400}”|\"[^\"]{0,400}\"");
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

    /** said：律师这一轮的话（开头那条与中途插话）。律师有一条要求记住、又不是问句，而回答的开头或结尾说了已经记住；回答里的引文不算。 */
    public static boolean claimed(List<String> said, String fullAnswer) {
        // 问题卡的回答里，问题那一行是模型写的
        if (said.stream().filter(Objects::nonNull).map(m -> plain(m.replaceAll("(?m)^Question:.*$", "")))
                .noneMatch(m -> ASKS.stream().anyMatch(m::contains) && QUESTION.stream().noneMatch(m::contains))) return false;
        String answer = QUOTED.matcher(fullAnswer).replaceAll(" ");
        String a = answer.length() <= 2 * ENDS ? answer : answer.substring(0, ENDS) + "\n" + answer.substring(answer.length() - ENDS);
        String text = plain(a);
        return CLAIMS.stream().anyMatch(text::contains);
    }

    private static String plain(String s) {
        return s.replace('’', '\'').toLowerCase(Locale.ROOT);
    }
}
