// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.assignment.StandingRequest;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 律师自己打的话里有没有要助理记住一件事：assistant_remember 只有在有时才执行。只认中文和英文。
 * 宁可漏认：漏认时模型会问一句，错认就会把模型自己的推断存成以后每次都带上的「事实」。
 */
public final class RememberRequest {
    private RememberRequest() {}

    /** 更长或分段的消息多半带着粘贴的材料，只认开头第一句。 */
    static final int MAX_TYPED_LENGTH = 200;
    private static final int CI = Pattern.CASE_INSENSITIVE;

    /** 引号里的是引述；尖括号里的是标签。 */
    private static final Pattern QUOTED = Pattern.compile("“[^”]*”|「[^」]*」|『[^』]*』|《[^》]*》|\"[^\"]*\"|<[^>]*>");
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?；;\\n])|(?<=\\.)(?=\\s)");
    private static final Pattern TAG_QUESTION = Pattern.compile("[，,]\\s*(?:好吗|可以吗|行吗|好不好|ok|okay|please)\\s*[？?]", CI);
    private static final Pattern QUESTION = Pattern.compile("(?:[？?]|吗|么|没有)\\s*[。.]?\\s*$");
    private static final Pattern POLITE = Pattern.compile(
            "(?:能|可以|可否|能否|能不能|可不可以)(?:请你|麻烦你)?(?:帮我|替我)(?:记住|记一下|记下)"
                    + "|\\b(?:can|could|would|will) you (?:please )?(?:remember|note|keep in mind) that (?:I|we|my|our|the|all|this)\\b", CI);

    /** 写进文书、转告别人的「记住」不是对助理说的。 */
    private static final String TO_OTHERS = "^(?:(?!写明|写上|写清|写进|写一句|注明|告诉|告知|通知|叮嘱|嘱咐|转告|提醒|[函信]里|函中|信中|合同里|协议里|条款里|纪要里).)*?";
    private static final Pattern ZH_ASK = Pattern.compile(TO_OTHERS + "(?:"
            + "(?<![我他她它们人方户告师员官能会已经没曾易以])(?<!我要)(?<!我得)(?:记住|记一下|记下来?+|记着|帮我记|请记(?!录|载|得|账))(?!了|的|过|录)"
            // 「别忘了附上证据」是这一次要做的事，不是要记住的事
            + "|(?:别|不要|勿)忘(?:了|记)?(?!了|记|写|附|加|带|发|查|把|在|给|标|核|列|注|引|提|改|补|署|盖|签|抄|问|看|检|更|存|打|说|将|用|做|交)"
            + ")");
    private static final Pattern ZH_FROM_NOW = Pattern.compile(
            "(?:^|[，,：:])\\s*(?:请你?|你|那|我们?|麻烦你?)?(?:以后|今后|往后|从现在起|从今以后)"
                    + "(?!.*(?:双方|甲方|乙方|被告|原告|当事人|对方)(?!名称|的)).{0,20}?(?:都|一律|统一|不要|别|按)");
    private static final Pattern ZH_DONT = Pattern.compile("(?:不用|不要(?!忘)|(?<![特分区])别(?!忘)|不必|无需|不需要|先不|没让你|没要你|不许)[^，,]{0,6}?(?:记(?!录|载)|存)");

    private static final String EN_START = "(?:^|[:,]\\s*|\\b(?:please|and|also|you to|you should)\\s+)";
    private static final Pattern EN_ASK = Pattern.compile(
            EN_START + "(?:remember|memori[sz]e)\\b(?!\\s+(?:to|when|how|what|who|where|why|if)\\b)"
                    + "|" + EN_START + "(?:keep|bear) (?:in mind|(?:this|that|it) in mind)\\b"
                    + "|^(?:please )?(?:note (?:that|down)\\b|make a note\\b|save (?:this|that|it) (?:to|as|in) )"
                    + "|" + EN_START + "(?:don't|do not|never) forget\\s*(?:that\\b|[:,]|(?:I|my|we|our)\\b)", CI);
    private static final Pattern EN_FROM_NOW = Pattern.compile(
            "^(?:please )?(?:from now on|going forward)\\b(?!.*\\b(?:part(?:y|ies)|shall|defendant|plaintiff|tenant|landlord)\\b)", CI);
    private static final Pattern EN_DONT = Pattern.compile(
            "\\b(?:don't|do not|no need to|needn't|never|stop)\\s+(?:remember|sav(?:e|ing)|memori[sz]e|note)", CI);

    /** 这一轮律师说过的话（开头那条与中途插话，按先后）：最后一条表了态的算数，「不用记了」收回前面的。 */
    public static boolean in(List<String> messages) {
        boolean asked = false;
        for (String m : messages) {
            if (asks(m)) asked = true;
            else if (m != null && (ZH_DONT.matcher(typed(m)).find() || EN_DONT.matcher(typed(m)).find())) asked = false;
        }
        return asked;
    }

    /** 这一条消息是不是要助理记住一件事。 */
    public static boolean asks(String message) {
        if (message == null) return false;
        String text = typed(message);
        boolean pasted = text.length() > MAX_TYPED_LENGTH || text.contains("\n\n");
        for (String s : SENTENCE.split(text)) {
            String sentence = TAG_QUESTION.matcher(s).replaceAll("").strip();
            if (sentence.isEmpty()) continue;
            if (asksInSentence(sentence)) return true;
            if (pasted) return false;
        }
        return false;
    }

    private static boolean asksInSentence(String s) {
        if (ZH_DONT.matcher(s).find() || EN_DONT.matcher(s).find()) return false;
        if (QUESTION.matcher(s).find()) return POLITE.matcher(s).find();
        if (ZH_ASK.matcher(s).find() || EN_ASK.matcher(s).find()) return true;
        // 「以后每周一都发我……」是交办，不是要记住的习惯
        return (ZH_FROM_NOW.matcher(s).find() || EN_FROM_NOW.matcher(s).find()) && !StandingRequest.matches(s);
    }

    /** 律师自己说的那部分：问题卡的回答只留所选项与补充（问题是模型写的），去掉引述，繁体归一。 */
    private static String typed(String message) {
        String t = message.strip();
        if (AskUserQuestion.isAnswerMessage(t)) {
            t = t.replaceAll("(?m)^Question:.*$", "").replaceAll("(?m)^(?:Selected:|Other:|- )[ \\t]*", "")
                    .replaceAll("</?ask_user_answer[^>]*>", "").strip().replaceAll("\\n{2,}", "\n");
        }
        t = QUOTED.matcher(t.replace('’', '\'')).replaceAll(" ").replaceAll("\\R", "\n").replaceAll("\\n[ \\t]+\\n", "\n\n");
        return t.replace('記', '记').replace('後', '后').replace('從', '从').replace('現', '现').replace('別', '别')
                .replace('幫', '帮').replace('請', '请').replace('來', '来').replace('們', '们').replace('統', '统');
    }
}
