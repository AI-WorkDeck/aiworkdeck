// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.assignment.StandingRequest;
import com.checkba.service.assistant.RememberForm;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 案件对话里，律师自己打的话有没有说「以后都这样」：有，答完才问要不要记（dev-board#2816 第二步）。只认中文和英文。
 * 宁可漏：漏了律师再说一遍就是，错了就是在打扰人。
 *
 * <p>「要求记住」与「以后都照这样」由 {@link RememberForm} 判断，和助理对话是同一处；这里只去掉案件对话里不该问的。
 */
public final class KeepRequest {
    private KeepRequest() {}

    private static final int CI = Pattern.CASE_INSENSITIVE;
    /** 更长的消息多半带着粘贴的材料：只看开头几行和最后两行。 */
    private static final int LONG = 600;
    /** 判断只看这么多字的头尾；真人打的话到不了这个长度。 */
    private static final int MAX = 20_000;
    private static final Pattern TAG = Pattern.compile("<([^\\s<>/]{1,20})>");
    private static final Pattern QUOTED = Pattern.compile("“[^”]{0,400}”|「[^」]{0,400}」|『[^』]{0,400}』|\"[^\"]{0,400}\"|《[^》]{0,100}》");
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?；;\\n])|(?<=\\.)(?=\\s)");
    private static final Pattern QUESTION = Pattern.compile("(?:[？?]|吗|呢)[\\s。.]*$");
    /** 「对方来函如下：……」：冒号后面是别人的话。 */
    private static final Pattern REPORTED = Pattern.compile("(?:来函|来信|来件|函件|邮件|短信|原文|条款|写道|写着|(?<!我)说|称|如下|\\b(?:email|letter|message|clause|says|said|wrote|reads|states))[^：:。]{0,16}[：:]", CI);
    private static final Pattern TEAM = Pattern.compile("我们组|团队|全所|律所都|所里都|\\b(?:our|the) (?:team|firm|office)\\b", CI);
    private static final Pattern NOT_KEPT = Pattern.compile("(?:不用|不必|无需|不需要|不要|别)(?!忘)[^，,]{0,4}(?:以后|记(?!录))|\\b(?:no need to|needn't|don't|do not)\\s+(?:remember|do (?:it|this)|save)\\b", CI);

    /** 「提醒客户别忘了带身份证」：要别人记的。 */
    private static final Pattern FOR_OTHERS = Pattern.compile("(?:提醒|告诉|转告|通知|叮嘱)(?!我)[^，,。]{0,12}(?:记|忘)|\\b(?:remind|tell|ask)\\s+(?!me\\b)[^.;,]{0,40}?\\b(?:remember|forget)\\b", CI);

    private static final Pattern LASTING = Pattern.compile("以后|今后|往后|从现在起|从今以后|每次|总是|一律|永远|from now on|going forward|in (?:the )?future|always|every time|each time|never", CI);
    /** 只管这一次的，和只是提醒它做完手上这件事的：「别忘了更新目录」。 */
    private static final Pattern ONCE = Pattern.compile("这次|本次|这一次|这回|这一[稿版份封]|这[稿份封]|(?:别|不要)忘(?:了|记)?(?![了记，,：:])|\\b(?:this (?:time|once|draft|letter|version)|don't forget to|do not forget to|remember to)\\b", CI);
    /** 「别忘了，……」「别忘了以后都……」「Don't forget that ……」：RememberForm 拿不准的，这里后面接着一整句话才算。 */
    private static final Pattern NOT_FORGET = Pattern.compile("(?:别|不要)忘(?:了|记)?(?:[，,：:]|(?=以后|今后|往后|从现在起|从今以后|每次|一律))|\\b(?:don't|do not) forget(?: that\\b|[,:])", CI);
    /** 「记录一下今天会议的要点」：要的是一份纪要。 */
    private static final Pattern MINUTES = Pattern.compile("记[^，,。]{0,10}(?:会议|庭审|开庭|谈话|通话|访谈|讨论)[^，,。]{0,8}(?:内容|要点|过程|经过|情况|意见|决议|结论)");
    /** 「合同里加一条：以后都用书面通知」：冒号后面是要写进文件的字。 */
    private static final Pattern FOR_THE_FILE = Pattern.compile("(?:[加写补插][上入进充]?|增加|添加|补充)[^：:，,。]{0,8}[条款句段话][^：:，,。]{0,4}[：:]|改[成为][：:]|\\b(?:add|insert|include)\\b[^:.]{0,40}\\b(?:clause|sentence|paragraph|section|line|term)\\b[^:.]{0,20}:", CI);

    /** 「以后所有案件，日期一律……」「从现在起，条款编号……」：停顿不算另起一句。 */
    private static final Pattern LEAD = Pattern.compile("(从现在起|从今以后|以后|今后|往后)(?:(?:所有|每个|全部)的?(?:案件|案子|项目|客户)[里中]?)?[，,]"
            + "|\\b(from now on|going forward),? (?:in|for|on) (?:all|every|any) (?:of )?(?:my |our )?(?:matters?|cases?|projects?|clients?),", CI);

    private static final Pattern ALL_MATTERS = Pattern.compile("(?<!不是)(?:所有|每个|每一个|全部|任何|不管哪个|不论哪个|无论哪个)的?(?:案件|案子|项目|客户)"
            + "|(?<!not )\\b(?:all|every|any|each)\\s+(?:of\\s+)?(?:my\\s+|our\\s+|the\\s+)?(?:matters?|cases?|projects?|clients?)\\b", CI);

    /** 这一轮律师说过的话（开头那条与中途插话）里，有没有要长期照办的。 */
    public static boolean in(List<String> said) {
        return said.stream().filter(Objects::nonNull).anyMatch(KeepRequest::matches);
    }

    public static boolean matches(String message) {
        if (message == null || message.isBlank() || TEAM.matcher(typed(message)).find()) return false; // 团队的规矩另有去处
        for (String s : sentences(message)) {
            if (!StandingRequest.matches(s) && (RememberForm.asks(s) || NOT_FORGET.matcher(s).find() || RememberForm.wishesForLater(LEAD.matcher(s).replaceAll(m -> m.group(1) == null ? m.group(2) : m.group(1))))) return true;
        }
        return false;
    }

    /** 律师自己说了用在所有案件。 */
    public static boolean allMatters(List<String> said) {
        return said.stream().filter(Objects::nonNull).filter(KeepRequest::matches)
                .anyMatch(m -> sentences(m).stream().anyMatch(s -> ALL_MATTERS.matcher(s).find()));
    }

    /** 律师自己的陈述句：去掉粘贴的整块、引文、问句、不要记的，遇到「来函如下：」就停。 */
    private static List<String> sentences(String message) {
        List<String> out = new ArrayList<>();
        for (String raw : SENTENCE.split(typed(message))) {
            String s = raw.strip().replaceFirst("[。！!；;.]+$", "");
            if (s.isEmpty()) continue;
            if (REPORTED.matcher(s).find() && !s.startsWith("记住") || FOR_THE_FILE.matcher(s).find()) break;
            if ((ONCE.matcher(s).find() || MINUTES.matcher(s).find()) && !LASTING.matcher(s).find()) continue;
            if (!QUESTION.matcher(s).find() && !NOT_KEPT.matcher(s).find() && !FOR_OTHERS.matcher(s).find()) out.add(s);
        }
        return out;
    }

    /** 律师这条消息里自己说的部分：去掉粘贴的整块；太长就只留开头几行和最后两行。 */
    static String spoken(String message) {
        String t = message.length() <= MAX ? message : message.substring(0, MAX / 2) + "\n" + message.substring(message.length() - MAX / 2);
        t = t.replaceAll("\\R", "\n").replace('’', '\'');
        if (AskUserQuestion.isAnswerMessage(t)) t = t.replaceAll("(?m)^Question:.*$|^(?:Selected:|Other:|- )[ \\t]*", "").replaceAll("</?ask_user_answer[^>]*>", "");
        t = withoutBlocks(t).strip();
        if (t.length() <= LONG) return t;
        List<String> lines = t.lines().filter(l -> !l.isBlank()).toList();
        List<String> kept = new ArrayList<>(lines.subList(0, Math.min(3, lines.size())));
        if (lines.size() > 3) kept.addAll(lines.subList(Math.max(3, lines.size() - 2), lines.size()));
        return String.join("\n", kept.stream().map(l -> l.length() > LONG ? l.substring(0, LONG) : l).toList());
    }

    /** 去掉 {@code <名称>…</名称>} 包着的粘贴内容；没有收尾的标记不算。 */
    private static String withoutBlocks(String text) {
        StringBuilder out = new StringBuilder();
        var tag = TAG.matcher(text);
        int from = 0;
        while (tag.find()) {
            if (tag.start() < from) continue;
            String close = "</" + tag.group(1) + ">";
            int end = text.indexOf(close, tag.end());
            if (end < 0) continue;
            out.append(text, from, tag.start()).append('\n');
            from = end + close.length();
        }
        return out.append(text.substring(from)).toString();
    }

    private static String typed(String message) {
        String t = QUOTED.matcher(spoken(message)).replaceAll(" ").strip();
        return t.replace('後', '后').replace('從', '从').replace('現', '现').replace('總', '总').replace('記', '记').replace('個', '个')
                .replace('項', '项').replace('別', '别').replace('幫', '帮').replace('請', '请').replace('寫', '写').replace('換', '换');
    }
}
