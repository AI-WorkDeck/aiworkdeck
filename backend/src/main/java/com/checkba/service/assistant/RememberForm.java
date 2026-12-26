// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.LangText;
import com.checkba.util.ZhHantConverter;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 对话里存助理记忆只有一种写法：律师的消息以「记住：」/ "Remember:" 开头，冒号后那一行由程序照原字存。
 *
 * <p>别的说法都不存，按三档决定要不要说「这条没有存进记忆」。底线：回答自称记下了，就一定有这句。
 * <ol>
 * <li>{@link #asks}：明确对助理说、要它记住。这句放在回答最前面。只收有把握的形式，认不出的落到第二档也不会漏。</li>
 * <li>{@link #mentions}：有记忆类的词，但拿不准（起草指令里的「别忘了」、粘贴的文字、说别人的）。只有回答
 *     {@link #claimsSaved 自称已存} 才在末尾补。</li>
 * <li>都没有：什么也不做。（{@link #keeps} 的「以后都……」与第二档同样处理。）</li>
 * </ol>
 */
public final class RememberForm {
    private RememberForm() {}

    private static final Pattern FORM = Pattern.compile("(?:[请請]|please\\s{1,3})?(?:[记記]住|remember)[：:](.*)", Pattern.CASE_INSENSITIVE);
    private static final String NOT_SAVED_ZH = "这条没有存进记忆。要我长期记住，请用“记住：”开头告诉我，或在「记忆」页添加。";
    private static final String NOT_SAVED_EN = "This was not saved to memory. To have me remember it, start your message with \"Remember:\" or add it on the Memory page.";
    private static final List<String> NOT_SAVED_FORMS = List.of(NOT_SAVED_ZH, ZhHantConverter.toTraditional(NOT_SAVED_ZH), NOT_SAVED_EN);
    private static final String NOT_SAVED_FOR_MODEL = "[Added by the app, not your words: the lawyer was told that what they asked to have remembered was not saved. Do not repeat this line.]";

    /** 别人的话：引号、书名号、代码块、引用行。 */
    private static final Pattern QUOTED = Pattern.compile("「[^」]{0,1000}」|『[^』]{0,1000}』|“[^”]{0,1000}”|\"[^\"]{0,400}\"|《[^》]{0,100}》|(?s:```.{0,4000}?```)|(?m:^ {0,3}>.*$)");
    /** 判定前把繁体的这些字换成简体，下面的词只写一份。 */
    private static final String HANT = "記幫別後從現來統寫換稱標應須雙賣買證當將對給沒個還過這為總條嗎麼請讓會備錄紀協無題經憶裡";
    private static final String HANS = "记帮别后从现来统写换称标应须双卖买证当将对给没个还过这为总条吗么请让会备录纪协无题经忆里";

    // ---- 第一档。分句开头：行首、标点之后；冒号后面与「翻译下面这段：」换行后的第一句多是粘贴的，不算。
    private static final String START = "(?:^|[，,。；;！!？?]|(?<![：:\\s])\\s{0,3}\\n|\\n\\s{0,3}\\n)\\s{0,3}";
    private static final Pattern ZH_ASK = Pattern.compile(
            START + "(?:另外|对了|顺便|然后|还有|小助理|这一点|这个|这些|上面这些|刚才说的|请|麻烦|劳烦|务必|一定要?|你|您|能不能|可不可以|可以|能|先|也|都|要|得|再){0,5}[ ，]?"
                    + "(?:记 ?(?:一下|下来|着|牢|好|一笔|录一下)|纪一下|记住(?!了?(?:吗|什么|哪些|东西))|(?:存|备忘)一下|留个底)"
                    + "|" + START + "(?:请你?|麻烦你?|顺便|另外)记下"
                    + "|(?<!不用|不要|别)[帮替给]我(?:先|也|都|再)?(?:记(?!账|者|录(?!一下))|纪一下|留个底|做个备忘)"
                    + "|你[先也都要得]?记(?:一下|着|下(?!的)|牢)"
                    + "|(?<!没|没有|不|不要)(?:存|记|写|加|添加|保存)[到进入在]你?的?记忆"
                    + "|" + START + "(?:也|请|你)?(?:别忘了|不要忘[了记]|别忘记)我(?!方)");
    private static final Pattern EN_ASK = Pattern.compile(
            "(?:(?:^|[.,;!?]|(?<![:\\s])\\s{0,3}\\n|\\n\\s{0,3}\\n)\\s{0,3}|\\b(?:and|also) )(?:(?:please|pls|also|and|then|so|but|hey|ok|by the way|can you|could you|would you|will you|you should|you must|i want you to|i'd like you to),? ){0,3}"
                    + "(?:remember\\b(?! to\\b| things| anything)|(?:make|take) a note\\b(?! of (?!this|that|it\\b))|note for me|(?:note|write|jot) (?:this|that|it) down"
                    + "|(?:save|store|add|put|commit|keep) (?:(?:this|that|it) )?(?:to|in|into) (?:your )?memory"
                    + "|(?:note that|(?:keep|bear) in mind(?: that)?|don't forget(?: that)?|do not forget(?: that)?) (?:i|i'm|i'll|i've|my)\\b)|\\b(?:can|could|would) you (?:please )?note that\\b");

    // ---- 第二档：词表宁宽。「登记」不是「记」。
    private static final Pattern MEMORY_WORD = Pattern.compile("(?<!登)记(?![者账])|纪一下|忘|存一下|存到|留个?底|备忘|请注意|mark ?一下"
            + "|remember|rember|forget|\\bnot(?:e|ed|ing)\\b|\\bmemor|in mind\\b|\\bjot|\\bwrite (?:this|that|it) down|\\b(?:save|store|keep) (?:this|that|it)\\b");
    /** 整条消息只是在打听它记得什么。前面说了事情再问「记住了吗」不在此列。 */
    private static final Pattern INQUIRY = Pattern.compile("\\s*(?:你?(?:还|都|能|会){0,2}记[住得](?:了|过|东西)?(?:什么|哪些|吗)[^，。！？?\\n]{0,12}|你?[还都]?记得[^，。！？?\\n]{1,20}(?:吗|什么|哪些[^，。！？?\\n]{0,6})"
            + "|(?:what )?(?:do|did|have) you (?:still )?remember(?:ed)?\\b[^.!?\\n]{0,60}|can you remember things)[？?。.！!\\s]{0,5}");

    /** 只是像要长期照办的词，{@link #keeps} 与 {@link #wishesForLater} 共用。 */
    private static final String ZH_LATER = "(?:以后|今后|往后|从现在起|从今以后|每次|总是|下次|统一(?!社会))";
    private static final String EN_LATER = "(?:from now on|going forward|in (?:the )?future|every time|next time|always|never)";
    private static final Pattern LATER = Pattern.compile(ZH_LATER + "|记得|\\b" + EN_LATER + "\\b");
    /** 弱词在分句开头（或「我的……以后」），同一分句里接着说怎么做；弱词后可以有逗号。 */
    private static final Pattern ZH_WISH = Pattern.compile(START + "(?:请|那么?|另外|还有|麻烦|我们?的?[^，。！？?\\n]{0,10})?" + ZH_LATER + "(?!再|有空|双方|各方)，?"
            + "[^，,。；;！!？?\\n]{0,24}?(?:都(?![很没会有挺在能拖])|一律|统一|不要|别|不用|改用|先|写(?!错)|用(?!错)|按|照|放|加|去掉|叫|称|标|留|附|署|抄|空)");
    private static final String EN_DO = "(?:use|write|put|add|keep|call|spell|refer|start|begin|end|cite|quote|include|avoid|leave|format|sign|address|say|never|don't|do not|drop|remove|follow|do it|answer|reply|respond|cc|copy|send|draft|make|give|show)";
    private static final Pattern EN_WISH = Pattern.compile("(?:^|[.,;!\\n])\\s{0,3}(?:(?:please|also|and|so|but|ok|okay) ){0,2}"
            + "(?:(?:from now on|going forward|in (?:the )?future|every time|next time)\\b[^.;!?\\n]{0,60}?\\b|(?:always|never) (?:(?:please|also|just|only) ){0,2})" + EN_DO + "\\b");
    /** 讲当事人的句子：合同里的「今后甲方不得……」「the seller shall ……」。 */
    private static final Pattern PARTIES = Pattern.compile("(?:[甲乙丙]方|卖方|买方|出租人|承租人|当事人)[^，。]{0,6}(?:应|须|不得|有权|负责|承担|可以)|\\bshall\\b");
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！!？?；;\\n])|(?<=\\.)(?=\\s)");
    private static final Pattern QUESTION = Pattern.compile("[？?]|吗");

    // ---- 回答自称已存：先看有没有这种说法，再看它前面是不是否定、假设、或说的是别人。
    private static final String NOTED = "(?=\\s*(?:[.,:;!—–-]|$)|(?: down)? (?:that|this|it|your|the client)\\b)";
    private static final Pattern CLAIM = Pattern.compile("已经?[^，。\\n]{0,15}?(?:(?<![登标])记(?:住|下|好|上|着|在|录(?!在案))|存下|存好|保存[^，。\\n]{0,8}?(?:偏好|习惯|要求)|[存写加][到进入][^，。\\n]{0,6}?记忆)"
            + "|(?:记住|记下|记着|记好|记录下来)[了啦咯]|记下(?:[：:]|$)|会(?:一直)?记(?:住|着|得)|(?<![要让叫])我(?:来|先)?记(?:住|下|着)|记在心|不会忘"
            + "|\\b(?:i've|i have|i|been|is|it's|it)(?: \\w+)? (?:noted|remembered)\\b" + NOTED + "|\\brecorded that\\b|\\bmade a (?:mental )?note\\b|\\b(?:won't|will not|never) forget\\b"
            + "|\\b(?:saved|stored|recorded|added) [^.\\n]{0,40}?\\b(?:memory|preference|for future|for next time)\\b|\\bi've got (?:this|that|it) (?:saved|noted|down)\\b|\\bconsider (?:this|that|it) (?:remembered|saved|noted)\\b"
            + "|\\bi(?:'ll| will)(?: (?:certainly|definitely|also|always|be sure to|make sure to))? (?:remember|note" + NOTED + "|save this|(?:save|store) (?:it|that) [^.\\n]{0,30}(?:memory|preference)|make a note|(?:keep|bear) (?:this|that|it) in mind)\\b"
            + "|^\\W*(?:[\\w ]{1,12}, )?(?:duly )?noted\\b(?=\\s*(?:[.,:;!—–-]|for |that |$))|[,—–-] noted\\W*$|\\bnoted for future");
    private static final Pattern NOT_A_CLAIM = Pattern.compile("(?:没(?!问题)|未|无法|不(?!过|但|仅|客气))[^，。]{0,8}$|(?:如果|假如|若您?|只要)|(?:证人|原告|被告|对方|他们?|她们?|客户|自己)(?:也|还|都|当时|已经?|清楚地){0,2}$"
            + "|\\bif you\\b|\\bunless\\b|(?:\\bnot|n't|\\bnever|\\bcannot|\\bunable)\\b[^.]{0,30}$|\\b(?:he|she|they|witness) (?:\\w+ )?$");

    /** 消息只看开头这么多字和末尾一段；回答只看两头。 */
    private static final int HEAD = 4_000, TAIL = 1_000, ENDS = 400;

    /** 要存的话；不是这种写法、或冒号后面没有字，为空串。 */
    public static String words(String message) {
        if (message == null) return "";
        String line = message.stripLeading().lines().findFirst().orElse("");
        Matcher m = FORM.matcher(line);
        if (!m.matches()) return "";
        String words = m.group(1).strip();
        return words.length() <= AssistantService.MAX_MEMORY ? words : words.substring(0, AssistantService.MAX_MEMORY).strip();
    }

    /** 没有存时给律师看的那一句（界面语言）。 */
    public static String notSaved() {
        return LangText.of(NOT_SAVED_ZH, NOT_SAVED_EN);
    }

    /** 历史里的那一句换成一行说明给模型看：它知道没存，但不会当成自己说过的话照抄。 */
    public static String forModel(String answer) {
        if (answer == null) return null;
        for (String form : NOT_SAVED_FORMS) answer = answer.replace(form, NOT_SAVED_FOR_MODEL);
        return answer;
    }

    /** 这一轮什么也没存、回答写完了，要不要说「没有存进记忆」。said：律师这一轮的话（开头那条与中途插话）。 */
    public static boolean owesNotSaved(List<String> said, String fullAnswer) {
        return said.stream().anyMatch(RememberForm::asks)
                || claimsSaved(fullAnswer) && said.stream().anyMatch(m -> mentions(m) || keeps(m));
    }

    /** 第一档：明确对助理说、要它记住一件事；引文里的不算。拿不准的返回假，归 {@link #mentions}。 */
    public static boolean asks(String message) {
        String text = withoutQuotes(own(message));
        return !words(message).isEmpty() || ZH_ASK.matcher(text).find() || EN_ASK.matcher(text).find();
    }

    /** 第一、二档：有记忆类的词，在哪里、对谁说都算；只有整条都在打听它记得什么的不算。 */
    public static boolean mentions(String message) {
        String text = own(message);
        return asks(message) || MEMORY_WORD.matcher(text).find() && !INQUIRY.matcher(text).matches();
    }

    /** 没有明确要求，只有「以后 / 每次 / 记得 / always」这类弱词；问句、引文不算。 */
    public static boolean keeps(String message) {
        String text = withoutQuotes(own(message));
        return !QUESTION.matcher(text).find() && LATER.matcher(text).find() && !asks(message);
    }

    /** 回答的开头或结尾自称已经记住。否定、假设、说别人的、引文、程序自己的那一句不算。 */
    public static boolean claimsSaved(String fullAnswer) {
        if (fullAnswer == null) return false;
        String ends = ends(fullAnswer, ENDS, ENDS);
        for (String form : NOT_SAVED_FORMS) ends = ends.replace(form, "\n");
        for (String sentence : SENTENCE.split(withoutQuotes(plain(ends)))) {
            Matcher m = CLAIM.matcher(sentence);
            while (m.find()) if (!NOT_A_CLAIM.matcher(sentence.substring(0, m.start())).find()) return true;
        }
        return false;
    }

    /** 弱词站在分句开头、接着说怎么做：「以后都用全称」。问句、引文、讲当事人的句子不算。 */
    public static boolean wishesForLater(String message) {
        StringBuilder text = new StringBuilder();
        for (String sentence : SENTENCE.split(withoutQuotes(own(message)))) {
            String s = sentence.strip();
            if (!s.endsWith("？") && !s.endsWith("?") && !s.endsWith("吗") && !PARTIES.matcher(s).find()) text.append(sentence);
        }
        return ZH_WISH.matcher(text).find() || EN_WISH.matcher(text).find();
    }

    /** 律师自己的话：问题卡的回答里，问题那一行是模型写的。 */
    private static String own(String message) {
        return message == null ? "" : plain(ends(message, HEAD, TAIL).replaceAll("(?m)^Question:.*$", ""));
    }

    private static String ends(String s, int head, int tail) {
        return s.length() <= head + tail ? s : s.substring(0, head) + "\n" + s.substring(s.length() - tail);
    }

    private static String withoutQuotes(String s) {
        return QUOTED.matcher(s).replaceAll(" ");
    }

    private static String plain(String s) {
        StringBuilder out = new StringBuilder(s.replace('’', '\'').toLowerCase(Locale.ROOT).replace("dont ", "don't ").replace("記著", "记着").replace("记著", "记着"));
        for (int i = 0; i < out.length(); i++) {
            int at = HANT.indexOf(out.charAt(i));
            if (at >= 0) out.setCharAt(i, HANS.charAt(at));
        }
        return out.toString();
    }
}
