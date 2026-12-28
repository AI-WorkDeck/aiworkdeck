// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 律师自己的话里有没有明确要求记日程、建期限或设提醒（dev-board#2895）。要求了，{@code task_create} 照旧直接保存；
 * 没有（只是问日期、说不要、说得含糊）就先出确认卡。只看用户自己打的字：文件、附件、工具结果、引用的文字都不算，
 * 也不看模型怎么说。宁可多出一张卡，不可多写一条。
 *
 * <p>只认中文和英文的说法；其他语言一律出卡。
 */
public final class ScheduleRequest {

    private ScheduleRequest() {}

    enum Verdict {
        /** 明确要求记下来。 */ ASK,
        /** 说不要、收回、带条件、要等他先定，或读不清哪些是他自己的话：到此为止，不再往前找。 */ REFUSE,
        /** 没说到这件事。 */ NEUTRAL
    }

    /** 自己打的话不会太长；长的多半是粘贴的邮件或文书。 */
    private static final int MAX_TYPED_LENGTH = 200;
    /** 交办内容只读这么长。 */
    private static final int MAX_INSTRUCTION_LENGTH = 4000;

    private static final int I = Pattern.CASE_INSENSITIVE;

    /**
     * @param messages          本轮用户自己的话，按先后（开头那句、中途插的话）
     * @param previousAssistant 助理上一条回复；「加吧」「yes, add them」这类短答要靠它才知道加的是什么
     */
    public static boolean asked(List<String> messages, String previousAssistant) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Verdict v = ofMessage(messages.get(i), previousAssistant);
            if (v != Verdict.NEUTRAL) return v == Verdict.ASK;
        }
        return false;
    }

    /**
     * 交办内容本身有没有要求记日程。长度与分段不限（交办就是他写的说明）；「有新期限就加到日程」里的条件说的是事实，算要求。
     * 「提醒我」在交办里说的多半是把结果告诉他，不算。
     */
    public static boolean askedByInstruction(String instruction) {
        if (instruction == null) return false;
        String all = simplified(instruction.substring(0, Math.min(instruction.length(), MAX_INSTRUCTION_LENGTH)));
        String own = ownWords(all);
        return own != null && !refuses(reminded(all)) && sentences(reminded(own)).stream().anyMatch(s -> asks(s, false));
    }

    static Verdict ofMessage(String message, String previousAssistant) {
        if (message == null || message.isBlank()) return Verdict.NEUTRAL;
        String raw = AskUserQuestion.isAnswerMessage(message) ? typedReply(message) : message.strip();
        if (raw.isEmpty()) return Verdict.NEUTRAL;
        // 先看长度再做别的：太长的不找要求，也不找撤回，一律出卡
        if (raw.length() > MAX_TYPED_LENGTH) return Verdict.REFUSE;
        String simplified = simplified(raw), own = ownWords(simplified);
        // 不要、条件、撤回连引用里的字一起看：看错了也只是多一张卡
        String all = reminded(simplified);
        if (own == null || refuses(all) || CONDITION.matcher(all).find() || withdraws(all)) return Verdict.REFUSE;
        String t = reminded(own);
        if (t.isBlank() || PARAGRAPH.matcher(raw).find()) return Verdict.NEUTRAL;
        if (SHORT_YES.matcher(t.strip()).matches()) {
            return previousAssistant != null && PROPOSAL.matcher(simplified(previousAssistant)).find()
                    ? Verdict.ASK : Verdict.NEUTRAL;
        }
        // 几行的消息只看第一行和最后一行：中间夹着的多半是粘贴的内容
        String[] lines = t.strip().split("\\R");
        String ends = lines.length < 3 ? t : lines[0] + "\n" + lines[lines.length - 1];
        return sentences(ends).stream().anyMatch(s -> asks(s, true)) ? Verdict.ASK : Verdict.NEUTRAL;
    }

    /** 确认卡、选择卡的回答里，只有「其他」后面是用户自己打的字；选项文字是模型写的。 */
    private static String typedReply(String message) {
        int at = message.indexOf("\nOther:");
        if (at < 0) return "";
        int end = message.indexOf("</ask_user_answer>", at);
        return message.substring(at + "\nOther:".length(), end < 0 ? message.length() : end).strip();
    }

    private static final Pattern PARAGRAPH = Pattern.compile("\\R[\\h]*\\R");

    private static final String OPENING = "“‘「『《〈«", CLOSING = "”’」』》〉»";

    /**
     * 去掉不是他自己说的部分：引用行、代码、标签块、各种引号里的字（可以跨行、可以套着）。引号处留个占位，句子还能看。
     * 引号或标签没配上对，分不清哪些是他的话，返回 null。从头到尾只走一遍。
     */
    private static String ownWords(String t) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < t.length(); ) {
            char c = t.charAt(i);
            int end = i + 1;
            String put = " X ";
            if (apostrophe(t, i)) put = "'";
            else if (OPENING.indexOf(c) >= 0) end = pairedEnd(t, i);
            else if (CLOSING.indexOf(c) >= 0) return null;
            else if (c == '"' || c == '\'' || c == '`') end = sameMarkEnd(t, i);
            else if (c == '<' && i + 1 < t.length() && latin(t.charAt(i + 1))) {
                end = tagEnd(t, i);
                put = " ";
            } else if ((c == '>' || c == '＞') && t.substring(t.lastIndexOf('\n', i) + 1, i).isBlank()) {
                end = t.indexOf('\n', i);
                if (end < 0) end = t.length();
                put = " ";
            } else if (c == ' ' || c == '\t' || c == '\u3000') put = out.length() > 0 && out.charAt(out.length() - 1) == ' ' ? "" : " ";
            else put = String.valueOf(c);
            if (end < 0) return null;
            out.append(put);
            i = end;
        }
        return out.toString();
    }

    private static boolean latin(char c) {
        return c < 0x250 && Character.isLetterOrDigit(c);
    }

    /** don't、client’s：夹在字母中间的不是引号。 */
    private static boolean apostrophe(String t, int i) {
        return "'‘’".indexOf(t.charAt(i)) >= 0 && i > 0 && i + 1 < t.length() && latin(t.charAt(i - 1)) && latin(t.charAt(i + 1));
    }

    /** 分左右的引号：按层配对。 */
    private static int pairedEnd(String t, int from) {
        StringBuilder open = new StringBuilder();
        for (int i = from; i < t.length(); i++) {
            char c = t.charAt(i);
            if (apostrophe(t, i)) continue;
            int close = CLOSING.indexOf(c);
            if (OPENING.indexOf(c) >= 0) open.append(CLOSING.charAt(OPENING.indexOf(c)));
            else if (close >= 0) {
                if (open.charAt(open.length() - 1) != c) return -1;
                open.setLength(open.length() - 1);
                if (open.length() == 0) return i + 1;
            }
        }
        return -1;
    }

    /** 不分左右的引号（" ' `）看不出套了几层：从第一个到最后一个全算引用；个数是单的就没配上。 */
    private static int sameMarkEnd(String t, int from) {
        char mark = t.charAt(from);
        int count = 0, last = from;
        for (int i = from; i < t.length(); i++) {
            if (t.charAt(i) != mark || apostrophe(t, i)) continue;
            count++;
            last = i;
        }
        if (count % 2 != 0) return -1;
        if (mark == '`') { // 三个一组的代码块要由三个收尾
            int opening = 0, closing = 0;
            while (from + opening < t.length() && t.charAt(from + opening) == mark) opening++;
            while (t.charAt(last - closing) == mark && last - closing > from) closing++;
            if (opening != closing) return -1;
        }
        return last + 1;
    }

    private static int tagEnd(String t, int from) {
        int nameEnd = from + 1;
        while (nameEnd < t.length() && (latin(t.charAt(nameEnd)) || "_-".indexOf(t.charAt(nameEnd)) >= 0)) nameEnd++;
        int length = nameEnd - from - 1, depth = 0;
        for (int i = from; i >= 0; i = t.indexOf('<', i + 1)) {
            boolean closing = t.startsWith("/", i + 1);
            int name = closing ? i + 2 : i + 1, after = name + length;
            if (!t.regionMatches(true, name, t, from + 1, length)
                    || after < t.length() && (latin(t.charAt(after)) || "_-".indexOf(t.charAt(after)) >= 0)) continue;
            depth += closing ? -1 : 1;
            if (depth == 0) {
                int end = t.indexOf('>', after);
                return end < 0 ? -1 : end + 1;
            }
        }
        return -1;
    }

    /** 「别忘了」「don't forget to」是要做，不是不做。 */
    private static String reminded(String t) {
        return t.replace('’', '\'').replaceAll("(?:不要|别|不能|勿)忘(?:了|记)?|记得", "")
                .replaceAll("(?i)\\b(?:do not|don'?t|never) forget to\\b", "please");
    }

    private static final String TRADITIONAL = "記錄曆幫請個條設創項進寫週號點麼嗎說別無須會來們後還沒過兩幾這裡裏檔報議煩開戶對證時間約條協儲歷為麽誰問郵樣儘當視決錯斷銷";
    private static final String SIMPLIFIED = "记录历帮请个条设创项进写周号点么吗说别无须会来们后还没过两几这里里档报议烦开户对证时间约条协储历为么谁问邮样尽当视决错断销";

    private static String simplified(String text) {
        StringBuilder sb = new StringBuilder(text);
        for (int i = 0; i < sb.length(); i++) {
            int at = TRADITIONAL.indexOf(sb.charAt(i));
            if (at >= 0) sb.setCharAt(i, SIMPLIFIED.charAt(at));
        }
        return sb.toString();
    }

    private static List<String> sentences(String text) {
        return List.of(text.split("(?<=[。！？!?；;])|(?<=\\.)\\s+|\\R"));
    }

    // ==================== 不要 / 先等等 ====================

    private static final Pattern ZH_REFUSE = Pattern.compile(
            "(?:不要|不用|不必|无需|无须|不需要|不想|不准|先不|暂不|别|勿|不|没让|没叫|没要)(?:你|再|帮我|给我|自动|擅自|急着|直接|往|先)*+(?:把[^，。；\\n]{0,20})?[^，。；\\n]{0,2}"
                    + "(?:加|记|建|创建|添|提醒|写|录|存|放|排|设|保存)"
                    + "|(?:日程|日历|待办|提醒|事项)[^。；\\n]{0,8}(?:不用|不必|不要|不需要|算了|就不|免了)"
                    + "|等我|待我|(?:我|让我)先?(?:再)?(?:看|确认|同意|核对|想)[^，。；\\n]{0,4}(?:后|了再|再|过)|确认后再|先问我|再说");
    private static final Pattern EN_REFUSE = Pattern.compile(
            "\\b(?:do not|don'?t|never|without|no need|not|hold off|doesn'?t|didn'?t|shouldn'?t|won'?t|stop|avoid|rather than|instead of)\\b"
                    + "[^.!?;\\n]{0,40}\\b(?:add|put|sav|enter|record|log|creat|schedul|set|remind|mak|book)"
                    + "|\\b(?:until|once|after|before|unless|when) I\\b|\\bnot yet\\b|\\bhold (?:off|on)\\b|\\bask me (?:first|before)\\b"
                    + "|\\blet me (?:check|confirm|decide|think|see|look)\\b", I);
    /** 带条件的话：聊天里一律先出卡。「如下、如期、例如」「when is the hearing」不是条件。 */
    private static final Pattern CONDITION = Pattern.compile(
            "如果|若(?!干)|倘|假如|假使|假设|假定|要是|万一|要不要|是否|该不该|只要|只有|除非|一旦|否则|凡是|但凡|每当|每次|前提(?![交醒出供示到请起])|取决于|看情况|先问"
                    + "|(?<![例比譬诸犹有不假])如(?!何|今|同(?!意)|期(?!满|限|间)|约(?!定|见|谈)|(?:下|上|此|图|实|常|旧|前|附)(?=$|[\\s：:，,。.；;、）)]|日|期限|事项|内容|所|面|列|几|的|三|两|表|件|记|填|告|加|写))"
                    + "|的话(?!题)|当(?!事人|庭|日|天|地|前|年|月|中|场|作|成|面|晚)[^，。；\\n]{0,30}时(?!间)"
                    + "|(?<![高中初平])等[^，。；\\n]{0,30}(?:后|再|就|才|了|时(?!间))|(?:^|[，。；、\\s要先请我])等[^。；\\n]{0,30}(?:后|再|就|才)"
                    + "|(?<![期招接对看款])待(?![办遇命])|视[^，。；\\n]{0,20}而定|看[^，。；\\n]{0,15}(?:再|而定)|视情况"
                    + "|有[^。；\\n]{0,15}就|(?:必要|需要|适当|合适)(?:时|再|就)|有(?:必要|需要)"
                    + "|(?:确定|确认|同意|批准|通过|收到|出来|下来|定了|到了|签了)[^。；\\n]{0,12}(?:后|时(?!间)|再|就)"
                    + "|\\b(?:if|whether|unless|until|till|provided|providing|assum(?:e|es|ed|ing)|suppos(?:e|ing)|in case|in the event|(?:as|so) long as"
                    + "|subject to|depend(?:s|ing|ent)?|contingent|conditional(?:ly)?|on (?:the )?condition|pending|otherwise|wherever"
                    + "|as soon as(?! possible)|(?:where|as) (?:necessary|needed|required|appropriate|applicable|possible))\\b"
                    + "|(?<!\\bat )\\bonce\\b|\\bwhen(?:ever)?\\b(?!'s|\\s+(?:is|are|was|were|do|does|did|will|can|should|must)\\b)"
                    + "|\\b(?:after|upon)\\b[^.!?;\\n]{0,60}\\b(?:agree|confirm|approv|consent|accept|sign|decid|recei|arriv)"
                    + "|\\bshould\\s+(?:the|an?|any|he|she|it|they|we|you|I|there|this|that|these|those|my|our|both|either)\\b"
                    + "|(?:^|[.!?;,\\n])\\s*(?:should|were|had)\\s", I);

    /** 单独一句「算了」「never mind」：前面的要求收回。 */
    private static final Pattern WITHDRAWAL = Pattern.compile(
            "(?:那就|那|还是|就|嗯|哦|呃|唉|哎|啊|你|请|麻烦|先)*+(?:算了|不用|不必|不要|不需要|不了|不对|不是|不行|不|先别|别|等等|等一?下|稍等|等会儿?|慢着|且慢"
                    + "|停下|停止|停一?下|停|打住|取消|撤回|作废|放着|放一放|放一下|不急|错了|搞错了|弄错了|免了|作罢)(?:吧|啊|呀|哦|了|一下|它|先|算了|不用|不必)*"
                    + "|(?:算了|取消|撤回|不用|不必|别).{0,12}|.{0,12}(?:算了|取消|作罢|免了|先放着|先放一放|不用了|不必了)(?:吧|了|啊)?"
                    + "|(?:(?:oh|ok|okay|actually|sorry|please|well|hmm|hey|just|and|but|then|yes)\\s+)*+"
                    + "(?:never ?mind|forget|stop|wait|cancel|scratch|hold (?:on|off)|hang on|no(?! (?:problem|worries))|nope|nah|not now|not anymore|leave (?:it|that|this|them)|skip (?:it|that|this|them)"
                    + "|drop (?:it|that|this|them)|undo|ignore|disregard|abort|pause|don'?t|do not|no need|one moment)(?:\\s.{0,40})?", I);

    private static boolean withdraws(String t) {
        for (String part : t.split("[，,。.！!；;？?、：:…—\\r\\n]+")) if (WITHDRAWAL.matcher(part.strip()).matches()) return true;
        return false;
    }

    private static boolean refuses(String t) {
        return ZH_REFUSE.matcher(t).find() || EN_REFUSE.matcher(t).find();
    }

    // ==================== 明确要求 ====================

    private static final String ZH_DEST = "(?:日程|日历|行事历|待办)";
    private static final String ZH_NOT_A_DOC = "(?!(?:里|中|上|内)?的|(?:里|中|上)?了|过|[^，。；\\n]{0,3}(?:清单|条款|表格|模板|说明|标题|格式|章节|功能|图))";
    private static final String ZH_COUNT = "(?:[一两二三四五六七八九十几\\d]*[个条项]|一下|些)";
    /** 记到日程、加入本案日历、放进待办、记个日程。 */
    private static final Pattern ZH_INTO = Pattern.compile(
            "(?:(?:添加|增加|加|记(?![得录者忆]))(?:一下|上)?(?:到|进|入|在|至)?" + ZH_COUNT + "?"
                    + "|(?:写|放|排|录|存|列|导|登记|同步|更新|保存)(?:到|进|入|在|至))"
                    + "(?:我们|我|本案|案件|这个案子|该案|案子|本项目|这个项目|项目)?的?新?的?" + ZH_DEST + ZH_NOT_A_DOC);
    /** 建一个期限、设个提醒、再建两个事项。 */
    private static final Pattern ZH_CREATE = Pattern.compile(
            "(?:(新建|创建|建立|建|记(?![得录者忆]))|(?:设置|设定|设|新增|增加|添加|加))(?:" + ZH_COUNT + "([^，。；：:\\n]{0,14}?)|新?)"
                    + "(期限|提醒|待办|日程|事项)" + ZH_NOT_A_DOC);
    /** 再建一个：2026-12-16 缴纳上诉费。 */
    private static final Pattern ZH_CREATE_DATED = Pattern.compile(
            "(?:新建|创建|建)[一两二三四五六七八九十几\\d]*[个条项]\\s*[：:，,]?\\s*(?:\\d{4}\\s*[-年/.]\\s*\\d{1,2}|\\d{1,2}\\s*[月/-]\\s*\\d{1,2})");
    private static final Pattern ZH_REMIND = Pattern.compile("提醒我(?!方|司|所|的|了|过)");
    private static final Pattern ZH_REMIND_WHAT = Pattern.compile(
            "[\\d一二三四五六七八九十][日号点天]|周|星期|礼拜|明天|后天|今天|今晚|明早|月|之前|上午|下午|交|开庭|去|打电话|联系|跟进|回复|付|缴|续|准备|参加|寄|签|要");
    /** 别的东西：文档、清单、合同条款，不是日程。 */
    private static final Pattern ZH_OTHER_THING = Pattern.compile(
            "文档|文件|表|报告|清单|合同|协议|备忘|函|幻灯|PPT|说明|分析|模板|方案|计划|规则|流程|条款|项目|案件|注意|争议|其他|其它|审议|审查|披露|重大|特别|核查|目录", I);
    private static final Pattern ZH_IN_DOC = Pattern.compile(
            "(?:合同|协议|文档|报告|清单|表格|表|意见书|备忘录|函|文件|邮件|PPT|稿子?|正文)(?:里面|里|中|内|末尾|最后|后面|开头|上)(?!面?的|约定|规定|写|提到|载明|所)[^，。；\\n]{0,8}$", I);
    private static final Pattern ZH_QUESTION = Pattern.compile("什么|哪|怎么|如何|多少|多久|几号|为什么|谁|有没有|是不是|请问|了吗|过吗|了没");
    private static final Pattern ZH_ASKING = Pattern.compile("[吗呢？?]");
    private static final Pattern ZH_POLITE = Pattern.compile("帮我|帮忙|麻烦|给我|请(?!问|教)");
    /** 前面这些说法：是已经做了、是他自己做、是别人说的，都不是要求。 */
    private static final Pattern ZH_NOT_ASKING = Pattern.compile(
            "已|刚|曾|没|未|自己|(?<![帮给替为])我(?:会|来|把|们会|们把|之后|待会|回头)"
                    + "|(?:说|称|写着|写道|要求|让我|叫我|来信|发来|转告|通知我)(?!明)[^。\\n]*$"
                    + "|(?:法院|法官|书记员|客户|对方|当事人|同事|助理|他们?|她|系统|邮件|短信)[^，,。；\\n]{0,8}$");

    private static boolean asks(String sentence, boolean remindCounts) {
        String s = sentence.strip();
        return !s.isEmpty() && (asksInChinese(s, remindCounts) || asksInEnglish(s, remindCounts));
    }

    private static boolean asksInChinese(String s, boolean remindCounts) {
        if (ZH_QUESTION.matcher(s).find()) return false;
        if (ZH_ASKING.matcher(s).find() && !ZH_POLITE.matcher(s).find()) return false;
        for (Matcher m = ZH_INTO.matcher(s); m.find(); ) if (zhOwnWish(s, m.start())) return true;
        for (Matcher m = ZH_CREATE.matcher(s); m.find(); ) {
            String gap = m.group(2) == null ? "" : m.group(2);
            // 「加一个付款期限」多半是改合同；期限只认「建」「记」
            if ("期限".equals(m.group(3)) && m.group(1) == null) continue;
            if ("事项".equals(m.group(3)) && m.group(2) == null && m.group(1) == null) continue;
            if (!ZH_OTHER_THING.matcher(gap).find() && zhOwnWish(s, m.start())) return true;
        }
        Matcher dated = ZH_CREATE_DATED.matcher(s);
        if (dated.find() && zhOwnWish(s, dated.start()) && !ZH_OTHER_THING.matcher(s.substring(dated.start())).find()) return true;
        if (!remindCounts) return false;
        for (Matcher m = ZH_REMIND.matcher(s); m.find(); ) {
            if (zhOwnWish(s, m.start()) && ZH_REMIND_WHAT.matcher(s).find()) return true;
        }
        return false;
    }

    private static boolean zhOwnWish(String s, int at) {
        String before = s.substring(0, at);
        String clause = before.substring(Math.max(before.lastIndexOf('，'), before.lastIndexOf(',')) + 1);
        return !ZH_NOT_ASKING.matcher(clause).find() && !ZH_REPORTED.matcher(before).find() && !ZH_IN_DOC.matcher(before).find();
    }

    private static final Pattern ZH_REPORTED = Pattern.compile("(?:说|称|写着|写道|来信|发来|转告)(?!明)|[：:]\\s*请");

    private static final String EN_LEAD = "(?:^|[,;:.\\-]\\s*|\\b(?:please|and|then|yes|ok|okay|also|just|now|kindly|so)\\s+"
            + "|\\b(?:want|need|like) you to\\s+|\\b(?:can|could|would|will) you\\s+(?:please\\s+|also\\s+|just\\s+)?)";
    private static final String EN_DEST = "(?:schedule|calendar|docket|diary|agenda|to-?do(?: list)?|task list|planner)";
    /** add it to the schedule、put these in my calendar。 */
    private static final Pattern EN_INTO = Pattern.compile(EN_LEAD
            + "(?:add|put|save|enter|record|log|place|book|include)\\b([^.!?;\\n]{0,120}?)\\b(?:to|in|into|on|onto)\\s+"
            + "(?:(?:my|the|our|this|matter|matter's|case|project|project's|firm)\\s+){0,3}" + EN_DEST
            + "\\b(?!\\s*(?:\\d|[a-h]\\b|(?:to|of|in|at)\\s+(?:the|this|our|a)\\b))", I);
    /** create a reminder、add a calendar entry。add/set a deadline 可能在说合同，不算。 */
    private static final Pattern EN_CREATE = Pattern.compile(EN_LEAD
            + "(?:(?:create|set up|make)\\b([^.!?;:\\n]{0,50}?)\\b(?:reminders?|deadlines?|tasks?|to-?dos?|(?:calendar|schedule|diary|docket) (?:entry|entries|events?|items?))"
            + "|(?:add|set)\\b([^.!?;:\\n]{0,50}?)\\b(?:reminders?|tasks?|to-?dos?|(?:calendar|schedule|diary|docket) (?:entry|entries|events?|items?)))\\b"
            + "(?!\\s*(?:list|table|clause|section|column|template|tracker|chart|summary|memo))", I);
    private static final Pattern EN_SCHEDULE = Pattern.compile(EN_LEAD + "schedule (?:a|an|the|this|it|that|these|them|those|my)\\b(?!\\s*$)|"
            + EN_LEAD + "schedule (?:it|them|these|this|those)\\b", I);
    private static final Pattern EN_REMIND = Pattern.compile("(?:" + EN_LEAD
            + "|(?:day|tomorrow|week|month|morning|afternoon|[ap]m|\\d)\\s*,?\\s+)remind me (?:again )?"
            + "(?:to|that|on|at|by|before|tomorrow|next|every|the day|in (?:a|an|one|two|three|\\d+)|a (?:day|week|month)|one|two|three|\\d+)\\b", I);
    private static final Pattern EN_OTHER_THING = Pattern.compile(
            "\\b(?:clauses?|contract|agreement|memo|document|section|letter|report|table|draft|provisions?|lease|paragraphs?|chart|timeline|part(?:y|ies)|definitions?|wording|assets?|propert(?:y|ies)|rows?|columns?|annex|exhibit|appendix|list)\\b", I);
    private static final Pattern EN_TO_DOC = Pattern.compile(
            "\\b(?:to|in|into|of|under)\\s+(?:(?:the|this|a|our|my)\\s+)?(?:\\w+\\s+)?(?:clause|contract|agreement|memo|document|section|letter|report|table|draft|provision|lease|deed|paragraph|appendix|annex)\\b", I);
    private static final Pattern EN_NOT_ASKING = Pattern.compile(
            "\\b(?:says?|said|wrote|writes|asked|asks|told|tells|states?|stated|reads?|requires?|according to|i'?ll|i will|i am|i'm|i|we'?ll|we will|they|he|she)\\b(?!\\s+(?:want|need|would like|'d like)\\b)", I);
    private static final Pattern EN_QUESTION = Pattern.compile("\\b(?:what|which|when|where|who|how|why)\\b", I);
    private static final Pattern EN_POLITE = Pattern.compile("\\b(?:please|(?:can|could|would|will) you)\\b", I);

    private static boolean asksInEnglish(String s, boolean remindCounts) {
        // 交办里的「when a notice arrives, …」是触发条件，不是在问
        if (EN_QUESTION.matcher(s).find() && (remindCounts || s.endsWith("?"))) return false;
        if (s.endsWith("?") && !EN_POLITE.matcher(s).find()) return false;
        for (Matcher m = EN_INTO.matcher(s); m.find(); ) {
            if (!EN_OTHER_THING.matcher(m.group(1)).find() && enOwnWish(s, m)) return true;
        }
        for (Matcher m = EN_CREATE.matcher(s); m.find(); ) {
            String gap = m.group(1) != null ? m.group(1) : m.group(2);
            if (!EN_OTHER_THING.matcher(gap).find() && enOwnWish(s, m)) return true;
        }
        Matcher schedule = EN_SCHEDULE.matcher(s);
        if (schedule.find() && enOwnWish(s, schedule)) return true;
        Matcher remind = EN_REMIND.matcher(s);
        return remindCounts && remind.find() && !EN_NOT_ASKING.matcher(s.substring(0, remind.start())).find();
    }

    private static boolean enOwnWish(String s, Matcher m) {
        return !EN_NOT_ASKING.matcher(s.substring(0, m.start())).find() && !EN_TO_DOC.matcher(s.substring(m.end())).find();
    }

    // ==================== 对上一轮提议的短答 ====================

    private static final Pattern SHORT_YES = Pattern.compile(
            "(?:(?:好的?|行|可以|对|是的?|嗯|ok|yes)[，,。！! ]*)?(?:请|那就|那|麻烦|帮我|你|就){0,2}(?:把)?(?:它们?|这些|这[两三四五几]?[个条项]|[两三四五]个)?(?:都|全部|全都|全|一起)?"
                    + "(?:加|记|建|录|添加)(?:上去|上|进去|进来|下来|入|一下|吧|了吧)[吧。！!]*"
                    + "|(?:(?:yes|yep|yeah|ok|okay|sure|great|good|right)[,.! ]+)?(?:please |do |go ahead and |just )*"
                    + "(?:add|put|save|record|enter|create|schedule|log) (?:it|them|those|these|both|all|that|all of (?:them|those|these)|all (?:two|three|four|five)|both of them)"
                    + "(?: in| all| there)?[, ]*(?:please|thanks|thank you)?[.!]*", I);
    /** 上一条回复里确实提议过记日程。 */
    private static final Pattern PROPOSAL = Pattern.compile(
            "(?:要|需要|可以|能|如需|是否|帮你|为你|替你)[^。！\\n]{0,60}(?:日程|日历|待办|提醒)|(?:日程|日历|待办|提醒)[^。！\\n]{0,20}(?:吗|？|\\?)"
                    + "|\\b(?:shall|should|can|could|would|want|like|happy to|let me know)\\b[^.!\\n]{0,120}\\b(?:schedule|calendar|docket|reminders?|to-?dos?)\\b", I);
}
