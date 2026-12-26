// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.LangText;
import com.checkba.util.ZhHantConverter;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 对话里存助理记忆只有一种写法：律师的消息以「记住：」/ "Remember:" 开头，冒号后那一行由程序照原字存。 */
public final class RememberForm {
    private RememberForm() {}

    private static final Pattern FORM = Pattern.compile("(?:[请請]|please\\s{1,3})?(?:[记記]住|remember)[：:](.*)", Pattern.CASE_INSENSITIVE);
    private static final String NOT_SAVED_ZH = "这条没有存进记忆。要我长期记住，请用“记住：”开头告诉我，或在「记忆」页添加。";
    private static final String NOT_SAVED_EN = "This was not saved to memory. To have me remember it, start your message with \"Remember:\" or add it on the Memory page.";
    private static final List<String> NOT_SAVED_FORMS = List.of(NOT_SAVED_ZH, ZhHantConverter.toTraditional(NOT_SAVED_ZH), NOT_SAVED_EN);
    private static final String NOT_SAVED_FOR_MODEL = "[Added by the app, not your words: the lawyer was told that what they asked to have remembered was not saved. Do not repeat this line.]";
    private static final List<String> CLAIMS = List.of("已记住", "记住了", "已记下", "记下了", "已存入记忆", "已存进记忆", "会记住",
            "记住：", "已按您的要求记住", "已按你的要求记住", "已为您记", "已为你记", "已帮您记", "已帮你记", "我记下：", "我来记下",
            "i'll remember", "i will remember", "i've remembered", "i have remembered", "saved to memory", "added to memory",
            "i've noted that", "noted for future", "i've made a note", "i have made a note", "noted:",
            "i've noted this", "i'll note", "i'll keep this in mind", "i'll save this");
    /** 问句里打听「记住了什么、记不记得住」的说法：去掉之后不再有要记的话，才不算要求；拿不准就算。 */
    private static final List<String> ABOUT_MEMORY = List.of("你记住了", "你都记住", "记住了吗", "记住了什么", "记住了哪些", "记住什么", "能记住东西", "能记住吗",
            "do you remember", "did you remember", "do you still remember", "have you remembered", "can you remember things");
    /** 「他住在杭州，记住了吗？」：刚说完一件事再确认，是要求。 */
    private static final Pattern TOLD_THEN_CHECKED = Pattern.compile("[^，,。！!？?\\n]{2}[，,]\\s{0,3}记住了吗");
    /** 只是像要长期照办：回答声称记住了才说。 */
    private static final List<String> KEEPS = List.of("以后", "今后", "每次", "记得", "from now on", "always");
    private static final List<String> QUESTION = List.of("?", "？", "吗");
    private static final Pattern QUOTED = Pattern.compile("「[^」]{0,1000}」|『[^』]{0,1000}』|“[^”]{0,1000}”|\"[^\"]{0,400}\"|《[^》]{0,100}》|(?s:```.{0,20000}?```)|(?m:^\\s{0,3}>.*$)");
    /** 判定前把繁体的这些字换成简体，下面的词只写一份。 */
    private static final String HANT = "記幫別後從現來統寫換稱標應須雙賣買證當將對裡裏給沒個還過這為總結譯閱擬條併嗎麼誰兩請讓審會議備錄紀協報";
    private static final String HANS = "记帮别后从现来统写换称标应须双卖买证当将对里里给没个还过这为总结译阅拟条并吗么谁两请让审会议备录纪协报";

    /** 明说要记（「能帮我记一下……吗」也是）：没存就一定告诉律师，不看回答怎么说。 */
    private static final Pattern ASK = Pattern.compile("[帮替给]我[先也再都]?记|记一下|记住|记下来?|记着|别忘[了记]|不要忘[了记]?"
            + "|(?:存|记|写|加|放)[到进入在](?:你的?|长期)?记忆|remember|\\bnote that|\\btake note|(?:keep|bear) in mind|don't forget|do not forget|make a note");

    // 以下几类有把握不是对助理说的；其余照算（宁可多说一句「没存」，不能漏）。都只看那个词所在的分句，长度有上限。
    /** 「登记一下」「标记一下」「登记住所」里没有「记住」这个词。 */
    private static final Pattern OTHER_WORD = Pattern.compile("[登标速惦]$");
    private static final String ZH_THEY = "(?<![把将对帮替给让])(?:他|她|证人|被告人?|原告|被害人|嫌疑人|当事人|目击者|司机|员工|保安)(?:们|本人|自己)?";
    /** 「证人说他记住了车牌号」：说的是别人记没记住。 */
    private static final Pattern THEY = Pattern.compile(ZH_THEY + "(?:还|也|都|已经?|能|只|并)?$");
    private static final Pattern THEY_THEN = Pattern.compile(ZH_THEY + "(?:还|也|都|并)?(?:当时|当场|清楚地?|清晰地?|曾|没有?能?|未能?)$|被(?!你)[^你我]{0,8}$"
            + "|\\b(?:he|she|they|witness(?:es)?|defendants?|plaintiffs?|claimants?|drivers?|employees?|buyers?|sellers?|parties)(?: who)?"
            + "(?: (?:clearly|still|also|only|does|did|do|not|doesn't|didn't|don't|can|could|cannot|can't|couldn't|would|will|may|might|must|shall|should)){0,3} $");
    /** 「函里要写明 / the letter should note that」：写给文件看的。 */
    private static final Pattern IN_A_DOCUMENT = Pattern.compile("(?:备忘录|纪要|笔录|函|合同|协议|报告|清单|意见书)(?:里面?|中|上|内|末尾)[^你我]{0,6}$");
    private static final Pattern DOCUMENT_NOTES = Pattern.compile("\\b(?:letter|memo|email|draft|clause|agreement|contract|report|reply|recital|section|alert|article|brief|opinion)(?: (?:should|must|will|to|also)){1,3} $");
    /** 同一条消息的别处在让它起草或处理文件。 */
    private static final Pattern DRAFTING = Pattern.compile("起草|草拟|拟一?[份封个]|写一?[份封个篇段]|出一?[份封]|做一?[份张]|准备一?[份封]|生成一?[份封个]|整理成|改写|修改|总结|概括|翻译|回函|审查|审阅"
            + "|\\b(?:draft|redraft|write|prepare|revise|rewrite|summari[sz]e|translate|reply|respond|compose|proofread|edit|review)\\b");
    /** 分句里说的是长期的做法：不当成只管这一份文件的指令。 */
    private static final Pattern STANDING = Pattern.compile("when you|以后|今后|每次|每[份封个]|都|一律|\\b(?:always|every|each|all|from now on|in future|going forward|whenever)\\b");
    /** 「别忘了写付款期限」「remember to attach the exhibits」：宾语是这份文件里要写、要附的东西。 */
    private static final Pattern DRAFTING_OBJECT = Pattern.compile("^(?:要|得|也|再|在[^，。]{1,10}[里中上内后尾处]面?|把[^，。]{1,10})?"
            + "(?:写(?!字楼|错|给)|附(?!件|近|属)|加(?!班|盟|工|急)|列(?!席)|标(?!的|准|书)|注明|写明|引用|补(?!充协议|贴|偿|助)|留(?!置|学|意)|填)"
            + "|^[^，。你我]{0,10}(?:条款|附件|落款|签字栏|抬头|标题|目录|页码|编号)$"
            + "|^ to (?:also )?(?:attach|include|add|cite|mention|insert|list|enclose|quote|copy|cc|reference|state|sign|date|number|highlight|check|proofread)\\b"
            + "|^ (?:the|an?) (?:\\w{1,20} ){0,4}?(?:clause|exhibits?|attachments?|schedule|annex|signature block|table|headings?|footnotes?)$");
    /** 「起草一份备忘录，记下会议内容」。 */
    private static final Pattern MEETING_CONTENT = Pattern.compile("^(?:本次|这次|今天的?)?(?:会议|庭审|开庭|谈话|通话|访谈|讨论|双方|各方|询问)[^，。你我]{0,8}(?:内容|要点|过程|经过|情况|意见|决议|结论|事项|陈述|分歧)$");
    /** 「把我记下的要点整理成纪要」：说的是已经记下的东西。 */
    private static final Pattern ALREADY_NOTED = Pattern.compile("^来?的(?!是|话)");
    /** 只有它处理的那段文字、没有别的对象：「……请总结」「Summarize the following:」。 */
    private static final Pattern BARE_TASK = Pattern.compile("(?:^|[\\n。.!！，,；;）)] {0,3})(?:请|帮我|麻烦你?|请帮我|请你)?(?:总结|概括|翻译|归纳|提炼|解释|润色)(?:一下|成中文|为中文|要点|大意|意思)*[。.！!：:]?\\s{0,5}(?:$|\\n)"
            + "|(?:^|[\\n.!;)] {0,3})(?:please )?(?:summari[sz]e|translate|paraphrase|explain)(?: the above| the following| above)?(?: in \\w{1,12} \\w{1,12}| into \\w{1,12})?[.:!]?\\s{0,5}(?:$|\\n)");
    private static final Pattern FORMAL_NOTICE = Pattern.compile("note that|take note|in mind$");
    /** 「总结以下条款：……」冒号后到空行为止是粘贴的文字；其中有「另外 / 帮我 / 你 / 客户」的那一行照算。见 withoutPasted。 */
    private static final Pattern PASTE_VERB = Pattern.compile("总结|概括|翻译|归纳|提炼|解释|润色|改写|分析|审阅|审查|校对|回复|\\b(?:summari[sz]e|translate|paraphrase|explain|rewrite|proofread|review|analy[sz]e|shorten|reply|respond)\\b");
    private static final Pattern PASTE_POINTER = Pattern.compile("(?:以下|下面|下列|这[段条封句])(?!的?(?:几点|要求|事项|规则|格式|方式|步骤|原则))|\\b(?:following|below|this (?:clause|paragraph|email|letter|notice|text|passage|provision))\\b(?! (?:rules|points|instructions|requirements))");
    private static final Pattern TO_THE_ASSISTANT = Pattern.compile("另外|顺便|还有|[帮替给]我|你|客户|\\bclients?\\b|\\b(?:also|can you|could you|for me|by the way)\\b");

    /** 弱词站在分句开头，后面跟着「照办」类动词。 */
    private static final Pattern ZH_LATER = Pattern.compile("(?:^|[，,。；;！!\\n：:])\\s{0,5}(?:请|那|那么|另外|还有|麻烦)?(?:以后|今后|往后|从现在起|从今以后|每次|总是)(?!再|有空|双方|各方)"
            + "([^，,。；;！!？?\\n]{0,24}?(?:都(?!很|没|会|有|挺|在|能|可能)|一律|统一|不要|别|不用|改用|写(?!错)|用(?!错)|按|照|放|加|去掉|叫|称|标|留|附|署|抄|空))");
    private static final Pattern EN_LATER = Pattern.compile("(?:^|[.,;:!\\n])\\s{0,5}(?:please |also |and |so |but |ok |okay ){0,2}"
            + "(?:(?:from now on|going forward|in (?:the )?future|every time)\\b([^.;!?\\n]{0,60}?)|always (?:please |also |just |only ){0,2})"
            + "\\b(?:use|write|put|add|keep|call|spell|refer|start|begin|end|cite|quote|include|avoid|leave|format|sign|address|say|never|don't|do not|drop|remove|follow|do it)\\b");
    /** 讲当事人的分句：合同里的「今后甲方不得……」「in future the seller shall ……」。 */
    private static final Pattern PARTIES = Pattern.compile("(?:[甲乙丙]方|卖方|买方|出租人|承租人|当事人)[^，。]{0,6}(?:应|须|不得|有权|负责|承担|可以)"
            + "|\\bshall\\b|\\b(?:seller|buyer|tenant|landlord|lender|borrower|licensee|licensor|part(?:y|ies)|company|supplier|customer) (?:must|will|agrees?|may|should)\\b");
    private static final String CLAUSE_ENDS = "，。；！？,;!?\n";
    private static final Pattern SENTENCES = Pattern.compile("(?<=[。！!？?；;\\n])|(?<=\\.)(?=\\s)");
    private static final int CLAUSE = 80;
    /** 一条消息里看这么多处还没定，就算要求（粘贴的长文不逐处看完）。 */
    private static final int MAX_PLACES = 200;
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

    /**
     * 这一轮什么也没存时，要不要补那句「没有存进记忆」。said：律师这一轮的话（开头那条与中途插话）。
     * 明说要记的一定补；只是像要长期照办的（问句不算），回答的开头或结尾说了已经记住才补。两边的引文都不算。
     */
    public static boolean owesNotSaved(List<String> said, String fullAnswer) {
        if (said.stream().anyMatch(RememberForm::asks)) return true;
        return said.stream().anyMatch(RememberForm::keeps) && claimsSaved(fullAnswer);
    }

    /** 律师明确要求记住一件事。打听记忆的问句、引用与粘贴的文字、只管这份文件怎么写的指令不算；拿不准就算。 */
    public static boolean asks(String message) {
        String text = withoutPasted(withoutAboutMemory(own(message)));
        Matcher m = ASK.matcher(text);
        for (int seen = 0; m.find(); seen++) if (seen == MAX_PLACES || isForTheAssistant(text, m)) return true;
        return false;
    }

    /** 没有明确要求，只有「以后 / 每次 / always」这类弱词；问句不算。 */
    public static boolean keeps(String message) {
        String text = own(message);
        return !question(text) && KEEPS.stream().anyMatch(text::contains) && !asks(message);
    }

    /** 回答的开头或结尾自称已经记住；引文不算。 */
    public static boolean claimsSaved(String fullAnswer) {
        if (fullAnswer == null) return false;
        String answer = QUOTED.matcher(fullAnswer).replaceAll(" ");
        String text = plain(answer.length() <= 2 * ENDS ? answer : answer.substring(0, ENDS) + "\n" + answer.substring(answer.length() - ENDS));
        return CLAIMS.stream().anyMatch(text::contains);
    }

    /** 弱词站在分句开头、同一分句里接着说怎么做：「以后都用全称」。问句、引文、讲当事人的分句不算。 */
    public static boolean wishesForLater(String message) {
        String text = Stream.of(SENTENCES.split(own(message))).filter(sentence -> !sentence.strip().matches("(?s).*(?:[？?]|吗[。！!]?)$"))
                .collect(Collectors.joining());
        for (Pattern p : List.of(ZH_LATER, EN_LATER)) {
            Matcher m = p.matcher(text);
            while (m.find()) if (!PARTIES.matcher(clause(text, m.start() + 1, m.end())).find()) return true;
        }
        return false;
    }

    /** 律师自己的话：问题卡的回答里问题那一行是模型写的，引文是别人的。 */
    private static String own(String message) {
        if (message == null) return "";
        return plain(QUOTED.matcher(message.replaceAll("(?m)^Question:.*$", "")).replaceAll(" "));
    }

    private static String withoutPasted(String text) {
        for (int colon = nextColon(text, 0); colon >= 0; colon = nextColon(text, colon + 1)) {
            String lead = text.substring(Math.max(0, colon - CLAUSE), colon);
            lead = lead.substring(lead.lastIndexOf('\n') + 1);
            if (!BARE_TASK.matcher(lead).find() && !(PASTE_VERB.matcher(lead).find() && PASTE_POINTER.matcher(lead).find())) continue;
            int end = text.indexOf("\n\n", colon + 3);
            String pasted = end < 0 ? text.substring(colon + 1) : text.substring(colon + 1, end);
            String kept = pasted.lines().filter(line -> TO_THE_ASSISTANT.matcher(line).find()).collect(Collectors.joining("\n"));
            return text.substring(0, colon + 1) + "\n" + kept + (end < 0 ? "" : text.substring(end));
        }
        return text;
    }

    private static int nextColon(String text, int from) {
        while (from < text.length() && text.charAt(from) != '：' && text.charAt(from) != ':') from++;
        return from < text.length() ? from : -1;
    }

    /** 这一处「记」是不是对助理说的。只有写明的几类不算。 */
    private static boolean isForTheAssistant(String text, Matcher ask) {
        int s = ask.start(), e = ask.end();
        String word = ask.group(), clause = clause(text, s, e);
        String before = text.substring(clauseStart(text, s), s), after = text.substring(e, clauseEnd(text, e)).stripTrailing();
        if (OTHER_WORD.matcher(before).find() || THEY_THEN.matcher(before).find() || DOCUMENT_NOTES.matcher(before).find()
                || THEY.matcher(before).find() && (after.startsWith("了") || after.startsWith("的"))
                || word.matches("记下来?") && !before.matches(".*[要得该请]") && ALREADY_NOTED.matcher(after).find()) return false;
        if (FORMAL_NOTICE.matcher(word).find() && !TO_THE_ASSISTANT.matcher(clause).find() && BARE_TASK.matcher(text).find()) return false;
        if (word.contains("我") || STANDING.matcher(clause).find() || !draftsElsewhere(text, s, e)) return true;
        return !(DRAFTING_OBJECT.matcher(after).find() || IN_A_DOCUMENT.matcher(before).find()
                || word.matches("记下来?|记一下") && !before.endsWith("你") && MEETING_CONTENT.matcher(after).find());

    }

    private static boolean draftsElsewhere(String text, int s, int e) {
        int from = clauseStart(text, s), to = clauseEnd(text, e);
        Matcher m = DRAFTING.matcher(text);
        while (m.find()) if (m.end() <= from || m.start() >= to || m.end() <= s && text.substring(m.end(), s).contains(" and ")) return true;
        return false;
    }

    private static String clause(String text, int s, int e) {
        return text.substring(clauseStart(text, s), clauseEnd(text, e));
    }

    private static int clauseStart(String text, int s) {
        int i = s;
        while (i > 0 && s - i < CLAUSE && !endsClause(text, i - 1)) i--;
        return i;
    }

    private static int clauseEnd(String text, int e) {
        int i = e;
        while (i < text.length() && i - e < CLAUSE && !endsClause(text, i)) i++;
        return i;
    }

    private static boolean endsClause(String text, int i) {
        char c = text.charAt(i);
        return CLAUSE_ENDS.indexOf(c) >= 0 || c == '.' && (i + 1 == text.length() || Character.isWhitespace(text.charAt(i + 1)));
    }

    private static boolean question(String message) {
        return QUESTION.stream().anyMatch(message::contains);
    }

    private static String withoutAboutMemory(String message) {
        if (!question(message) && Stream.of("什么", "哪些").noneMatch(message::contains)) return message;
        if (TOLD_THEN_CHECKED.matcher(message).find()) return message;
        for (String phrase : ABOUT_MEMORY) message = message.replace(phrase, " ");
        return message;
    }

    private static String plain(String s) {
        StringBuilder out = new StringBuilder(s.replace('’', '\'').toLowerCase(Locale.ROOT));
        for (int i = 0; i < out.length(); i++) {
            int at = HANT.indexOf(out.charAt(i));
            if (at >= 0) out.setCharAt(i, HANS.charAt(at));
        }
        return out.toString().replace("记著", "记着");
    }
}
