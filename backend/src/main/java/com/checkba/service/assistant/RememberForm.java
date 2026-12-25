// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 对话里存助理记忆只有一种写法：律师的消息以「记住：」/ "Remember:" 开头，冒号后那一行由程序照原字存。 */
public final class RememberForm {
    private RememberForm() {}

    private static final Pattern FORM = Pattern.compile("(?:[请請]|please\\s{1,3})?(?:[记記]住|remember)[：:](.*)", Pattern.CASE_INSENSITIVE);
    private static final List<String> CLAIMS = List.of("已记住", "记住了", "已记下", "记下了", "已存入记忆", "已存进记忆", "会记住",
            "记住：", "已按您的要求记住", "已按你的要求记住", "已为您记", "已为你记", "已帮您记", "已帮你记", "我记下：", "我来记下",
            "i'll remember", "i will remember", "i've remembered", "i have remembered", "saved to memory", "added to memory",
            "i've noted that", "noted for future", "i've made a note", "i have made a note", "noted:",
            "i've noted this", "i'll note", "i'll keep this in mind", "i'll save this");
    /** 问句里打听「记住了什么、记不记得住」的说法：去掉之后不再有要记的话，才不算要求；拿不准就算。 */
    private static final List<String> ABOUT_MEMORY = List.of("你记住了", "你都记住", "记住了吗", "记住了什么", "记住了哪些", "记住什么", "能记住东西", "能记住吗",
            "你記住了", "你都記住", "記住了嗎", "記住了什麼", "記住了哪些", "記住什麼", "能記住東西", "能記住嗎",
            "do you remember", "did you remember", "do you still remember", "have you remembered", "can you remember things");
    /** 明说要记（「能帮我记一下……吗」也是）：没存就一定告诉律师，不看回答怎么说。 */
    private static final List<String> ASKS = List.of("记一下", "记住", "帮我记", "记下来", "记下", "记着", "别忘了", "不要忘",
            "記一下", "記住", "幫我記", "記下來", "記下", "記著", "別忘了",
            "remember", "note that", "keep in mind", "don't forget", "do not forget", "make a note");
    /** 只是像要长期照办：回答声称记住了才说。 */
    private static final List<String> KEEPS = List.of("以后", "今后", "每次", "记得", "以後", "今後", "記得", "from now on", "always");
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

    /**
     * 这一轮什么也没存时，要不要补那句「没有存进记忆」。said：律师这一轮的话（开头那条与中途插话）。
     * 明说要记的一定补；只是像要长期照办的（问句不算），回答的开头或结尾说了已经记住才补。两边的引文都不算。
     */
    public static boolean owesNotSaved(List<String> said, String fullAnswer) {
        // 问题卡的回答里，问题那一行是模型写的
        List<String> own = said.stream().filter(Objects::nonNull)
                .map(m -> plain(QUOTED.matcher(m.replaceAll("(?m)^Question:.*$", "")).replaceAll(" "))).toList();
        if (own.stream().map(RememberForm::withoutAboutMemory).anyMatch(m -> ASKS.stream().anyMatch(m::contains))) return true;
        if (own.stream().noneMatch(m -> !question(m) && KEEPS.stream().anyMatch(m::contains))) return false;
        String answer = QUOTED.matcher(fullAnswer).replaceAll(" ");
        String a = answer.length() <= 2 * ENDS ? answer : answer.substring(0, ENDS) + "\n" + answer.substring(answer.length() - ENDS);
        String text = plain(a);
        return CLAIMS.stream().anyMatch(text::contains);
    }

    private static boolean question(String message) {
        return QUESTION.stream().anyMatch(message::contains);
    }

    private static String withoutAboutMemory(String message) {
        if (!question(message) && Stream.of("什么", "什麼", "哪些").noneMatch(message::contains)) return message;
        for (String phrase : ABOUT_MEMORY) message = message.replace(phrase, " ");
        return message;
    }

    private static String plain(String s) {
        return s.replace('’', '\'').toLowerCase(Locale.ROOT);
    }
}
