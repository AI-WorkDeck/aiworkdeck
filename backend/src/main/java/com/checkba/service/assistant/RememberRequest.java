// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.assignment.StandingRequest;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 律师自己打的话里有没有要助理记住一件事：assistant_remember 只有在有时才执行。只认中文和英文。
 * 宁可漏认：漏认时模型会问一句，错认就会把模型自己的推断存成以后每次都带上的「事实」。
 */
public final class RememberRequest {
    private RememberRequest() {}

    /** 更长或分段的消息多半带着粘贴的材料，只认开头第一句。 */
    static final int MAX_TYPED_LENGTH = 200;
    /** 律师的话最多看这么多字：先截短再匹配，粘贴几万字也不会拖住这一轮。 */
    static final int MAX_READ = 600;
    /** 截短之前要先去掉的外壳（问题卡、附件标记）只在这么多字里找。 */
    private static final int MAX_RAW = 4000;
    private static final int CI = Pattern.CASE_INSENSITIVE;

    /** 引号里的是引述；尖括号里的是标签。 */
    private static final Pattern QUOTED = Pattern.compile("“[^”]*”|「[^」]*」|『[^』]*』|《[^》]*》|\"[^\"]*\"|<[^>]*>");
    /** 英文句点后面有空格才算句末；Ms.、Ltd.、姓名缩写不算。 */
    private static final String FULL_STOP = "(?<=\\.)(?<!\\b(?:Mr|Ms|Mrs|Dr|No|Ltd|Inc|Co|Corp|St|vs?|[A-Z])\\.)(?=\\s)";
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?；;\\n])|" + FULL_STOP);
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？!?\\n]|" + FULL_STOP);
    private static final Pattern TAG_QUESTION = Pattern.compile("[，,]\\s*(?:好吗|可以吗|行吗|好不好|ok|okay|please)\\s*(?:[？?]|$)", CI);
    private static final Pattern QUESTION = Pattern.compile("(?:[？?]|吗|么|没有)\\s{0,3}[。.]?\\s{0,3}$");
    private static final Pattern POLITE = Pattern.compile(
            "(?:能|可以|可否|能否|能不能|可不可以)(?:请你|麻烦你)?(?:帮我|替我)(?:记住|记一下|记下)"
                    + "|\\b(?:can|could|would|will) you (?:please )?(?:remember|note|keep in mind) that (?=(?:I|we|my|our|the|all|this)\\b)", CI);

    /** 写进文书、转告别人的「记住」不是对助理说的。 */
    private static final String TO_OTHERS = "^(?:(?!写明|写上|写清|写进|写一句|注明|告诉|告知|通知|叮嘱|嘱咐|转告|提醒|[函信]里|函中|信中|合同里|协议里|条款里|纪要里).)*?";
    private static final Pattern ZH_ASK = Pattern.compile(TO_OTHERS + "(?:"
            + "(?<![我他她它们人方户告师员官能会已经没曾易以])(?<!我要)(?<!我得)(?<ask>(?:请|帮我|替我)?记(?:住|一下|下来?+|着)|帮我记|请记(?!录|载|得|账))(?!了|的|过|录)"
            // 「别忘了附上证据」是这一次要做的事，不是要记住的事
            + "|(?<forget>(?:别|不要|勿)忘(?:了|记)?)(?!了|记|写|附|加|带|发|查|把|在|给|标|核|列|注|引|提|改|补|署|盖|签|抄|问|看|检|更|存|打|说|将|用|做|交)"
            + ")");
    private static final Pattern ZH_FROM_NOW = Pattern.compile(
            "(?:^|[，,：:])\\s*(?:请你?|你|那|我们?|麻烦你?)?(?:以后|今后|往后|从现在起|从今以后)"
                    + "(?!.{0,60}(?:双方|甲方|乙方|被告|原告|当事人|对方)(?!名称|的)).{0,20}?(?:都|一律|统一|不要|别|按)"
                    + "|^(?:请你?|你|麻烦你?)?每次.{0,20}?都");
    private static final Pattern ZH_DONT = Pattern.compile("(?:不用|不要(?!忘)|(?<![特分区])别(?!忘)|不必|无需|不需要|先不|没让你|没要你|不许)[^，,]{0,6}?(?:记(?!录|载)|存)");

    private static final String EN_START = "(?:^|[:,]\\s*|\\b(?:please|and|also|you to|you should)\\s+)";
    private static final Pattern EN_ASK = Pattern.compile(
            EN_START + "(?:remember|memori[sz]e)\\b(?!\\s+(?:to|when|how|what|who|where|why|if)\\b)"
                    + "|" + EN_START + "(?:keep|bear) (?:in mind|(?:this|that|it) in mind)\\b"
                    + "|^(?:please )?(?:note (?:that|down)\\b|make a note\\b|save (?:this|that|it) (?:to|as|in) (?:your |my |a )?memory\\b)"
                    + "|" + EN_START + "(?:don't|do not|never) forget\\s*(?:that\\b|[:,]|(?:I|my|we|our)\\b)", CI);
    private static final Pattern EN_FROM_NOW = Pattern.compile(
            "^(?:please )?(?:from now on|going forward|always)\\b(?!.{0,120}\\b(?:part(?:y|ies)|shall|defendant|plaintiff|tenant|landlord)\\b)", CI);
    private static final Pattern EN_DONT = Pattern.compile(
            "\\b(?:don't|do not|no need to|needn't|never|stop)\\s+(?:remember|sav(?:e|ing)|memori[sz]e|note)", CI);

    /** 转述别人的话：「对方函件内容如下：记住，……」。冒号后面的不是对助理说的。 */
    private static final Pattern REPORTED = Pattern.compile(
            "^[^：:]{0,80}?(?:说|写道|写着|称|表示|内容|如下|原文|来函|函件|邮件|短信|条款|约定|\\b(?:says?|said|writes?|wrote|reads?|reading|states?|email|letter|clause|message)\\b)[^：:]{0,20}[：:]", CI);

    /** 回答里说「已经长期记住」的话；「记下了」单说多半只是听懂了这次的要求，后面接着「以后……」才算。 */
    private static final Pattern CLAIM = Pattern.compile(
            "(?<![他她它们人方户员没未])(?:已(?:经)?记住|记住了(?!吗|什么|哪|以下|下面|\\s{0,3}[一二两三四五六七八九十\\d]{1,3}\\s{0,3}[条件])|已(?:经)?记下[：:])"
                    + "|已(?:经)?存[入进](?:了)?记忆|(?:我会|会一直|会长期)记住"
                    + "|(?<![他她它们人方户员没未])记下了[。，,！!]\\s{0,3}(?:以后|今后|往后|下次|每次)"
                    + "|\\bI(?:'ll| will) (?:always )?remember\\b(?! to\\b)|\\bI(?:'ve| have) (?:now )?remembered\\b"
                    + "|\\bI(?:'ve| have) (?:now )?(?:saved|added|noted) [^.!?\\n]{0,80}?\\b(?:to|in) (?:my |your )?memory\\b|(?m:^)[ \\t]{0,3}Remembered(?::| that\\b)", CI);

    /** 回答是不是声称已经记住 / 存进记忆。引述不算；律师问的就是记得什么时，不算。 */
    public static boolean claimsSaved(String asked, String answer) {
        if (answer == null) return false;
        String q = asked == null ? "" : typed(asked);
        if (QUESTION.matcher(q).find() && Pattern.compile("记住|记得|记忆|\\bremember|\\bmemor", CI).matcher(q).find()) return false;
        // 很长的回答（整篇草稿）只看开头和结尾：要说「记住了」就在这两处
        String a = answer.length() <= 2 * MAX_RAW ? answer : answer.substring(0, MAX_RAW) + "\n" + answer.substring(answer.length() - MAX_RAW);
        return CLAIM.matcher(QUOTED.matcher(a.replace('’', '\'')).replaceAll(" ")).find();
    }

    /** 这一轮律师说过的话（开头那条与中途插话，按先后）：最后一条表了态的算数，「不用记了」收回前面的。 */
    public static boolean in(List<String> messages) {
        boolean asked = false;
        for (String m : messages) {
            if (asks(m)) asked = true;
            else if (takesBack(m)) asked = false;
        }
        return asked;
    }

    private static boolean takesBack(String message) {
        if (AskUserQuestion.isAnswerMessage(message) && DECLINED.matcher(own(message)).find()) return true;
        return message != null && (ZH_DONT.matcher(typed(message)).find() || EN_DONT.matcher(typed(message)).find()) && !asks(message);
    }

    /** 要存的一条：from 是第几条律师的话；text 为空 = 要求记住，但没说清记什么。 */
    public record Save(int from, String text) {}

    /**
     * 这一轮下一条该存什么（存的是律师自己的话，不是模型写的）。said：引出问题卡的那条（可空）、这一条、中途插话；每条要求只存一次。
     * matters：这位助理负责的案件名，律师点名或在卡上选了其中唯一一个时写在前面。没有该存的为 null。
     */
    public static Save next(List<String> said, Set<Integer> used, List<String> matters) {
        Save unclear = null;
        for (int i = 0; i < said.size(); i++) {
            // 卡上的回答不单算一条：它回答的是前面那条要求
            boolean answered = i == 0 && said.size() > 1 && AskUserQuestion.isAnswerMessage(said.get(1));
            if (i == 1 && asks(said.get(0)) && AskUserQuestion.isAnswerMessage(said.get(1))) continue;
            if (used.contains(i) || !asks(said.get(i)) || said.subList(i + 1, said.size()).stream().anyMatch(RememberRequest::takesBack)) continue;
            String text = stored(said.get(i), answered ? said.get(1) : null, said, matters);
            if (!text.isEmpty()) return new Save(i, text);
            if (unclear == null) unclear = new Save(i, "");
        }
        return unclear;
    }

    /** 律师这条话里要记住的那句（去掉「记住」之类的话头），加上卡上选的案件或内容；没说清记什么为空串。 */
    static String stored(String message, String answer, List<String> turn, List<String> matters) {
        String words = content(message);
        if (words.isEmpty()) return "";
        String picked = answer == null ? "" : own(answer).replaceAll("\\n+", "、");
        String where = picked + "\n" + message;
        String matter = named(where, matters);
        // 案件只在这一轮别处点过名时，关于律师本人的习惯不归到那个案件上
        if (matter == null && !PERSONAL.matcher(words).find()) {
            matter = named(turn.stream().filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.joining("\n")), matters);
        }
        boolean english = !Pattern.compile("\\p{IsHan}").matcher(words).find();
        if (!picked.isEmpty() && !YES.matcher(picked).matches() && !asks(picked) && (matter == null || !picked.contains(matter))) {
            words += (english ? ", " : "，") + picked;
        }
        if (matter != null && !words.contains(matter)) words = matter + (english ? ": " : "：") + words;
        return fit(words);
    }

    /** 超过上限时停在最后一个完整的句子；一句就超过的停在逗号，再没有才硬截。 */
    private static String fit(String words) {
        if (words.length() <= AssistantService.MAX_MEMORY) return words;
        String cut = words.substring(0, AssistantService.MAX_MEMORY);
        for (String marks : List.of("。！？!?；;\n", "，,、")) {
            for (int i = cut.length() - 1; i > 0; i--) if (marks.indexOf(cut.charAt(i)) >= 0) return tidy(cut.substring(0, i));
        }
        return cut;
    }

    /** 卡上选了「好」「保存这条」一类：只是同意，不是要记的内容。 */
    private static final Pattern YES = Pattern.compile("(?:是的?|对|好的?|要|可以|确认|(?:保存|存|记)[^，,]{0,4}|yes\\b.{0,12}|ok|okay|sure|save\\b.{0,12}|remember\\b.{0,12})", CI);
    /** 卡上选了不要的：说法不一，拿不准时不存。 */
    private static final Pattern DECLINED = Pattern.compile("(?m)^(?:不|别|无需|取消|算了|暂不|先不|no\\b|not\\b|don't|don’t|do not|never|cancel|skip)", CI);
    private static final Pattern PERSONAL = Pattern.compile("我|以后|今后|往后|从现在起|从今以后|每次|\\b(?:I|my|me|from now on|going forward|always)\\b", CI);
    /** 「下面这几条：」后面整段都是要记的。 */
    private static final Pattern LIST_INTRO = Pattern.compile("^\\s*(?:(?:下面|以下|如下|这几)[^：:\\n]{0,8}|the following[^:\\n]{0,20}|these[^:\\n]{0,12})?[：:]\\s*(?=\\S)", CI);
    private static final Pattern LEAD = Pattern.compile("^[\\s：:，,、。.!！-]*(?:(?:that|of)\\b)?[\\s：:，,]*(?:(?:这一?[条点个]|this)\\s*[：:]\\s*)?", CI);
    private static final Pattern TAIL = Pattern.compile("(?:[\\s，,；;。.!！？?]|(?<=.)吗(?=[？?\\s]*$))+$");
    /** 去掉这些还剩下字，才算说清了记什么。 */
    private static final Pattern POINTER = Pattern.compile("[这那]一?(?:条|个|点|些|件事|句话?|几[条点句])|以上|上面|刚才|前面|你说|结论|内容|要点|的|话|哦|啊|吧|了|它"
            + "|\\b(?:this|that|it|these|those|the|above|for me|please)\\b|[\\s\\p{P}]", CI);
    private static final Pattern WHOLLY_QUOTED = Pattern.compile("(?s)“[^“”]+”|「[^「」]+」|『[^『』]+』|\"[^\"]+\"");
    private static final Pattern TASK = Pattern.compile("起草|帮我|写一|改一|\\b(?:draft|write)\\b", CI);

    private static String named(String text, List<String> matters) {
        List<String> hits = matters.stream().filter(m -> m != null && !m.isBlank() && text.contains(m)).distinct().toList();
        hits = hits.stream().filter(m -> hitsOnly(m, text, matters)).toList();
        return hits.size() == 1 ? hits.get(0) : null;
    }

    /** 名字是另一个点到的案件名的一部分时，以长的为准。 */
    private static boolean hitsOnly(String name, String text, List<String> matters) {
        return matters.stream().noneMatch(m -> m != null && !m.equals(name) && m.contains(name) && text.contains(m));
    }

    /** 这条话里每一处要求记住的内容，照原话；说不清记什么为空串。 */
    private static String content(String message) {
        String own = own(message), masked = mask(own);
        StringBuilder out = new StringBuilder();
        int done = 0;
        for (int[] at : requests(masked, false)) {
            if (at[0] < done) continue;
            var intro = LIST_INTRO.matcher(masked).region(at[1], masked.length()).useAnchoringBounds(true);
            // 「记住下面几条：1…2…」与「记住：」后面换行的，整段都是要记的
            boolean list = intro.find() && (!intro.group().strip().matches("[：:]") || intro.group().contains("\n"));
            int end = masked.length();
            var stop = SENTENCE_END.matcher(masked);
            if (!list && stop.find(at[1])) end = stop.start();
            String words = tidy(own.substring(list ? intro.end() : at[1], end));
            if (words.isEmpty() && !TASK.matcher(masked.substring(at[0], at[2])).find()) {
                words = tidy(own.substring(at[0], at[2])).replaceAll("^把|(?:这件事|这一?点|这个|请|please)$", "");
                words = tidy(words);   // 「客户都用全称，请记住」
            }
            done = end;
            if (WHOLLY_QUOTED.matcher(words).matches()) words = words.substring(1, words.length() - 1).strip();
            if (POINTER.matcher(words).replaceAll("").isEmpty()) continue;
            if (out.length() > 0) out.append(out.toString().matches("(?s).*\\p{IsHan}.*") ? "；" : "; ");
            out.append(words);
        }
        return out.toString();
    }

    private static String tidy(String s) {
        return TAIL.matcher(LEAD.matcher(TAG_QUESTION.matcher(s).replaceAll("")).replaceFirst("")).replaceFirst("").strip();
    }

    /** 这一条消息是不是要助理记住一件事。 */
    public static boolean asks(String message) {
        return message != null && !requests(typed(message), true).isEmpty();
    }

    /** 每处要求：{所在句子的开头, 要记的内容从哪里开始, 话头从哪里开始}，都是在 text 里的位置。 */
    private static List<int[]> requests(String text, boolean firstOnly) {
        List<int[]> found = new java.util.ArrayList<>();
        boolean pasted = text.replaceAll(" +", " ").length() > MAX_TYPED_LENGTH || Pattern.compile("\\n[ \\t]*\\n").matcher(text).find();
        int from = 0;
        for (String s : SENTENCE.split(text)) {
            int start = from + s.length() - s.stripLeading().length();
            from += s.length();
            var tag = TAG_QUESTION.matcher(s);
            String sentence = (tag.find() ? s.substring(0, tag.start()) : s).strip();
            if (sentence.isEmpty()) continue;
            int[] at = requestIn(sentence);
            var reported = REPORTED.matcher(sentence);
            boolean othersWords = reported.find() && (at == null || reported.end() - 1 <= at[0]);
            if (othersWords) break;   // 冒号后面都是别人的话
            if (at != null) found.add(new int[] {start, start + at[1], start + at[0]});
            if (pasted || firstOnly && at != null) break;
        }
        return found;
    }

    /** {话头开头, 内容开头}；这句没有要求记住为 null。 */
    private static int[] requestIn(String s) {
        if (ZH_DONT.matcher(s).find() || EN_DONT.matcher(s).find()) return null;
        var polite = POLITE.matcher(s);
        boolean question = QUESTION.matcher(s).find();
        if (question && !polite.find()) return null;
        var zh = ZH_ASK.matcher(s);
        if (zh.find()) {
            String group = zh.group("ask") != null ? "ask" : "forget";
            return new int[] {zh.start(group), zh.end(group)};
        }
        var en = EN_ASK.matcher(s);
        if (en.find()) return new int[] {en.start(), en.end()};
        if (question) return new int[] {polite.start(), polite.end()};
        // 「以后每周一都发我……」是交办，不是要记住的习惯；习惯照原句存
        for (Pattern p : List.of(ZH_FROM_NOW, EN_FROM_NOW)) {
            var m = p.matcher(s);
            if (m.find() && !StandingRequest.matches(s)) return new int[] {m.start(), m.start()};
        }
        return null;
    }

    private static String typed(String message) {
        return mask(own(message));
    }

    /** 律师自己说的那部分，照原字：问题卡的回答只留所选项与补充（问题是模型写的）。 */
    private static String own(String message) {
        String t = message.strip();
        t = FILE_MARK.matcher(t.substring(0, Math.min(t.length(), MAX_RAW)).replaceAll("\\R", "\n")).replaceAll(" ").strip();
        if (AskUserQuestion.isAnswerMessage(t)) {
            t = t.replaceAll("(?m)^Question:.*$", "").replaceAll("(?m)^(?:Selected:|Other:|- )[ \\t]*", "")
                    .replaceAll("</?ask_user_answer[^>]*>", "").strip().replaceAll("\\n{2,}", "\n");
        }
        return t.substring(0, Math.min(t.length(), MAX_READ));
    }

    /** 输入框里 @ 的文件：发给模型时是 {@code @{"fileId":"12","name":"…"}}。 */
    private static final Pattern FILE_MARK = Pattern.compile("\\s?@\\{\"(?:fileId|folderId)\":[^}]{0,400}(?:}|$)\\s?");

    /** 判断时引述换成同样长的空格、繁体归一：长度不变，位置与 {@link #own} 一一对应。 */
    private static String mask(String own) {
        String t = QUOTED.matcher(own.replace('’', '\'')).replaceAll(m -> " ".repeat(m.group().length()));
        return t.replace('記', '记').replace('後', '后').replace('從', '从').replace('現', '现').replace('別', '别')
                .replace('錄', '录').replace('載', '载').replace('賬', '账').replace('帳', '账').replace('過', '过').replace('幫', '帮').replace('請', '请').replace('來', '来').replace('們', '们').replace('統', '统');
    }
}
