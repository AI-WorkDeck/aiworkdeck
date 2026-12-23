// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回答里「日期 + 星期」成对出现而与日历不符时，在这一对后面加一条看得见的注（dev-board#2588）；<b>原文一个字都不改</b>：
 * 把输出里的注全部删掉，必须逐字等于输入（{@code WeekdayCheckPropertyTest}）。宁可少注，不可错注。
 *
 * <ul>
 *   <li>只核对星期。「明天 / tomorrow」可能是引文、旧消息里的，不核对，注里也不说；</li>
 *   <li>日期自己写了年份的（民国、令和这些换算成公历；换算不了的不核对）：不对就用确定的说法「（按日历，2026年12月24日是周四）」；</li>
 *   <li>没写年份的：先取离今天最近的那一次（按天数，跨年也对），按它的年份核对；星期不对、又没有别的年份说得通，才用假定的说法「（若指2026年，这一天是周四）」。
 *       <b>近档</b>（{@link #near}，临近的开庭与期限，记错代价最高）：只看用户的话与确实在说这个日期的那几处正文（{@link #scope}），
 *       里面任何一年星期成立、或有算不出是哪一年的说法（去年、佛历……）→ 不注。工具结果与隔段前文里的年份不算——案卷里总有往年的日期，算了就等于没有核对。
 *       <b>远档</b>：前文、本句、用户的话、工具结果里有任何别的年份（{@link Years}）→ 不注；</li>
 *   <li>写法只认没有歧义的（{@link #FORMS}）：2/1 这样分不清月日的、只写「25日」的，不认。</li>
 * </ul>
 *
 * <p>流式与整段是同一套判断、同一份全文缓冲：{@link #feed} 压住「可能是半个日期」的尾巴；要加注时最多压到本句结束。
 * 只用于给人看的回答：写进文档、计划、交办草稿的文字拿原文，见 {@link #withoutNotes}。
 */
public final class WeekdayCheck {

    // ==================== 写法 ====================

    private static final String S = "[ \\t\\u00a0*_]{0,4}";
    private static final String NOT_INSIDE_A_WORD = "(?<![\\w./\\\\=&?#%第-])(?<![\\p{L}\\p{N}]_)";

    private static final String ZH_WEEK = "(?:周|週|星期|礼拜|禮拜)";
    private static final String ZH_DAY = "[一二三四五六日天]";
    private static final String ISO = "(?<iy>\\d{4})(?<sep>[-/.])(?<im>\\d{1,2})\\k<sep>(?<id>\\d{1,2})(?!\\d)";
    /** 提示词里对照表自己的写法：12-24(四)。只认补零的两位，「3-5（二）」多半是条款号。 */
    private static final String MONTH_DAY = "(?<xm>\\d{2})-(?<xd>\\d{2})(?![\\d-])";
    /** 12/25：只认日大于 12 的。2/1、3/4 分不清哪个是月，一律不认；只写「25日」「the 25th」、没写月份的也不认。 */
    private static final String SLASH = "(?<sm>0?[1-9]|1[0-2])/(?<sd>1[3-9]|2\\d|3[01])(?![\\d/])";
    private static final String ZH_DATE = "(?:(?:(?<y>\\d{4}) ?年 ?|(?<rel>去年|今年|明年))?(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?[日号號]|" + ISO + "|" + MONTH_DAY + ")";
    private static final String ZH_NEAR = "(?:今天|今日|明天|明日|大?[后後]天|昨天|昨日|前天)";
    private static final String ZH_TIME = "(?:(?:上午|下午|晚上|晚|早上|早|中午|凌晨|傍晚|清晨) ?)?\\d{1,2}(?:[:：]\\d{2}|[点點時时](?:\\d{1,2}分|半)?)";
    private static final String ZH_THEN_TIME = "(?:上午|下午|晚|早|中午|凌晨|傍晚|清晨|\\d{1,2}[:：点點時时])";

    private static final String EN_MONTH = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?"
            + "|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)";
    private static final String EN_WEEKDAY = "(?:Mon(?:day)?|Tue(?:s(?:day)?)?|Wed(?:s|nesday)?|Thu(?:r(?:s(?:day)?)?)?|Fri(?:day)?"
            + "|Sat(?:urday)?|Sun(?:day)?)(?![A-Za-z])";
    // 年份用占有量词：认出了年份就不许回头当成没写年份
    private static final String EN_DATE = "(?:(?<mon>" + EN_MONTH + ")\\.? {1,2}(?<d>\\d{1,2})(?:st|nd|rd|th)?(?![\\dA-Za-z])(?:,? {1,2}(?<y>\\d{4})(?!\\d))?+"
            + "|(?<d2>\\d{1,2})(?:st|nd|rd|th)? {1,2}(?<mon2>" + EN_MONTH + ")(?![A-Za-z])(?:\\.?,? {1,2}(?<y2>\\d{4})(?!\\d))?+|" + ISO + "|" + MONTH_DAY + ")";
    private static final String EN_NEAR = "(?i:the day after tomorrow|today|tomorrow|yesterday)";
    private static final String EN_TIME = "(?:,?(?: at)? \\d{1,2}(?::\\d{2})?(?: ?[ap]\\.?m\\.?)?)";

    private record Form(boolean english, boolean table, boolean weekdayFirst, Pattern pattern) {
        static Form of(String kind, String regex) {
            return new Form(kind.contains("en"), kind.contains("table"), kind.contains("week"), Pattern.compile(regex));
        }
    }

    /** 认得的写法，其余一律不认。w = 星期。 */
    private static final List<Form> FORMS = List.of(
            // 12月24日（周三）、（明天，周三）、（周三上午9:30）、（本周三）；12月24日上午9:30（周三）
            Form.of("zh", NOT_INSIDE_A_WORD + ZH_DATE + S + "(?:" + ZH_TIME + S + ")?[（(] ?(?:" + ZH_NEAR + "[，,、/· ]{0,3})?(?:[本这這上下][个個]?)?"
                    + ZH_WEEK + "(?<w>" + ZH_DAY + ")(?! ?[、/至到和及，,~～–—-] ?" + ZH_WEEK + "?" + ZH_DAY + ")"
                    + "(?:(?=[ ，,、；;\\d上下晚早中凌傍清])[^（）()\\n周週星礼禮]{0,24})?[）)]"),
            // 12-24(三)、2026-12-24(三)
            Form.of("zh", NOT_INSIDE_A_WORD + "(?:" + ISO + "|" + MONTH_DAY + ")[（(](?<w>" + ZH_DAY + ")[）)]"),
            // 12月24日周三。、12月24日 周三上午9:30、12月24日是周三
            Form.of("zh", NOT_INSIDE_A_WORD + ZH_DATE + S + "是?(?:[本这這][个個]?)?" + ZH_WEEK + "(?<w>" + ZH_DAY + ")"
                    + "(?=" + S + "(?:[，。、；：！,.;:!）)|…]|\\s|\\z|" + ZH_THEN_TIME + "))"
                    + "(?!\\s*(?:[至到、和及与與或/~～–—-]\\s*)?" + ZH_WEEK + ZH_DAY + ")(?!\\s*(?:[均都皆全每]|先生|女士|律师|律師|法官))"),
            // 周三（12月24日）、本周三（12月24日 9:30）
            Form.of("zh week", ZH_WEEK + "(?<w>" + ZH_DAY + ")" + S + "[（(] ?" + ZH_DATE + "(?=[ ，,；;]*(?:[）)]|" + ZH_THEN_TIME + "))"),
            // （12月24日，周三）、（周三，12月24日）：逗号隔开的只认括号里的，「举证截止12月24日，周三开庭」是两件事
            Form.of("zh", NOT_INSIDE_A_WORD + ZH_DATE + S + "[，,] ?" + ZH_WEEK + "(?<w>" + ZH_DAY + ")(?=[）)])"),
            Form.of("zh week", "(?<=[（(])" + ZH_WEEK + "(?<w>" + ZH_DAY + ")[，,] ?" + ZH_DATE + "(?=[）)])"),
            // 12/25（周四）、周四（12/25）
            Form.of("zh", NOT_INSIDE_A_WORD + SLASH + S + "(?:" + ZH_TIME + S + ")?[（(] ?" + ZH_WEEK + "(?<w>" + ZH_DAY + ")(?=[ ，,；;]*(?:[）)]|" + ZH_THEN_TIME + "))"),
            Form.of("zh week", ZH_WEEK + "(?<w>" + ZH_DAY + ")" + S + "[（(] ?" + SLASH + "(?=[ ，,；;]*(?:[）)]|" + ZH_THEN_TIME + "))"),
            // December 24 (Wed)、December 24, 2026 (tomorrow, Wednesday)、2026-12-24 (Wed)、December 24 (Wednesday, 9:30 a.m.)
            Form.of("en", NOT_INSIDE_A_WORD + EN_DATE + EN_TIME + "?\\.?" + S + "[（(] ?(?:" + EN_NEAR + ",? )?(?<w>" + EN_WEEKDAY + ")\\.?"
                    + "(?:(?=[ ,;])(?![^()\\n]{0,30}" + EN_WEEKDAY + ")[^()（）\\n]{0,30})?[）)]"),
            // Wednesday, December 24、Wednesday December 24、Wed., Dec. 24, 2026
            Form.of("en week", "(?<![\\w'’./\\\\=&?#%-])(?<w>" + EN_WEEKDAY + ")\\.?,? (?:the )?" + EN_DATE
                    + "(?! ?(?:[–—-]|to|through|and|&) ?\\d{1,2}(?![\\d:]))(?! (?:is|was|are|were|will|has)\\b)"),
            // 12/25 (Thu)、Thursday 12/25、Thu, 12/25
            Form.of("en", NOT_INSIDE_A_WORD + SLASH + EN_TIME + "?" + S + "[（(] ?(?<w>" + EN_WEEKDAY + ")\\.? ?[）)]"),
            Form.of("en week", "(?<![\\w'’./\\\\=&?#%-])(?<w>" + EN_WEEKDAY + ")\\.?,? [（(]?" + SLASH + "(?! ?(?:[–—-]|to|through|and|&) ?\\d{1,2}(?![\\d:]))"),
            // Wednesday (December 24)
            Form.of("en week", "(?<![\\w'’./\\\\=&?#%-])(?<w>" + EN_WEEKDAY + ") [（(]" + EN_DATE + "(?= ?[）),])"),
            // 相邻两格：| 12月24日 | 周三 |、| Wednesday | December 24 |
            Form.of("zh table", NOT_INSIDE_A_WORD + ZH_DATE + S + "\\|" + S + ZH_WEEK + "(?<w>" + ZH_DAY + ")(?=" + S + "\\|)"),
            Form.of("zh table week", ZH_WEEK + "(?<w>" + ZH_DAY + ")" + S + "\\|" + S + ZH_DATE + "(?=" + S + "\\|)"),
            Form.of("zh table", NOT_INSIDE_A_WORD + SLASH + S + "\\|" + S + ZH_WEEK + "(?<w>" + ZH_DAY + ")(?=" + S + "\\|)"),
            Form.of("en table", NOT_INSIDE_A_WORD + SLASH + S + "\\|" + S + "(?<w>" + EN_WEEKDAY + ")(?=" + S + "\\|)"),
            Form.of("en table", NOT_INSIDE_A_WORD + EN_DATE + S + "\\|" + S + "(?<w>" + EN_WEEKDAY + ")(?=" + S + "\\|)"),
            Form.of("en table week", "(?<w>" + EN_WEEKDAY + ")" + S + "\\|" + S + EN_DATE + "(?=" + S + "\\|)"),
            // 12月25日 (Thu)
            Form.of("zh", NOT_INSIDE_A_WORD + ZH_DATE + S + "[（(] ?(?<ew>" + EN_WEEKDAY + ")\\.? ?[）)]"));

    // ==================== 前后文 ====================

    /** 日期前面是这些就不认：农历、「22日至24日」这类一个括号管几天的、碰巧像日期的编号与人名。 */
    private static final Pattern DATE_IN_DOUBT = Pattern.compile("(?:[农農阴陰旧舊][历曆]|腊月|臘月|正月|(?i:\\blunar(?: calendar)?))[^，。；\\n]{0,8}\\z|(?:[并並]非|不是) ?\\z"
            + "|(?:[日号號]|[-/]\\d{2}) ?(?:[至到、和及与與或/~～–—-]|以及) ?[*_]*\\z"
            + "|\\d(?:st|nd|rd|th)?,? ?(?:to|through|until|and|or|[&,/–—-]) ?[*_]*\\z"
            + "|(?i:\\b(?:every|each)) +\\z"
            + "|\\b(?:Judge|Justice|Mr\\.?|Ms\\.?|Mrs\\.?|Dr\\.?|Room|Exhibit|Ex\\.) \\z");
    private static final Pattern ZH_WEEKDAY_IN_DOUBT = Pattern.compile("(?:[每逢隔各至到和及与與~～–—一两二三四五六七八九十\\d-]|每[个個])\\z");
    private static final Pattern EN_WEEKDAY_IN_DOUBT = Pattern.compile("(?:day|(?<![A-Za-z])(?:Mon|Tues?|Wed|Thu|Thurs|Fri|Sat|Sun))\\.?[ ,]*(?:and|or|to|through|[&/–—-])? *\\z"
            + "|(?i:\\b(?:every|each)(?: other)?) *\\z|\\b(?:Black|Good|Ruby|Judge|Justice|Mr\\.?|Ms\\.?|Mrs\\.?) \\z");
    /** 缩写的星期打头时，前面得是行首、标点或介词：「The Baltimore Sun, March 5」是报纸。 */
    private static final Pattern ABBREVIATED_WEEKDAY_BEFORE = Pattern.compile("(?:^|[:;,(（|*•—–：，；、。>]|\\b(?i:on|by|until|till|from|before|after|since|due|is)) *\\z");
    /** 「编号：03-05(二)」「Section 12-24 (Sat)」：数字写法前面是这些，就是编号。 */
    private static final Pattern NUMBERED_THING = Pattern.compile("(?i)(?:编号|編號|[条條]款?|(?:\\d|[一二三四五六七八九十])款|[号號]|附件|附录|附錄"
            + "|\\b(?:sections?|sec\\.?|clauses?|articles?|art\\.?|nos?\\.?|rules?|paragraphs?|paras?\\.?|exhibits?|ex\\.|schedules?|appendix|items?)|§)\\s*[:：#]?\\s*\\z");
    /** 指着别的年份、又算不出是哪一年，或年年如此：这一对不加注。只看前一句与本句。 */
    private static final Pattern UNKNOWN_YEAR = Pattern.compile("(?:[次翌同当當往历歷那每]|前一|那一)年|年年|下一?年度|年[前后後]|当时|當時|那时|那時|彼时|彼時|此前"
            + "|(?i:\\b(?:previous|following|prior|that|same|every|each) year\\b|\\byears? (?:ago|earlier|later|before|after)\\b|\\b(?:annually|at the time|back then)\\b)");
    /** JSON 里插一句话就解析不了了：{@code "键":}，或整块以 { / ["… 开头。 */
    private static final Pattern JSON_KEY = Pattern.compile("([\"'])[^\"'\\n]*\\1\\s*:");
    private static final Pattern JSON_BLOCK = Pattern.compile("\\s*(?:\\{|\\[\\s*(?:[\"'{]|\\n))");

    /** 装着正文的标签；别的标签（工具参数、反问、计划、思考）里的不加注，也不拿来判断。 */
    private static final Set<String> PROSE_TAGS = Set.of("final", "walkthrough");
    private static final Set<String> TEXT_TAGS = Set.of("b", "strong", "i", "em", "u", "s", "p", "br", "hr", "div", "span", "font", "sub", "sup", "mark",
            "small", "ul", "ol", "li", "table", "thead", "tbody", "tr", "td", "th", "details", "summary", "h1", "h2", "h3", "h4", "h5", "h6");
    private static final Pattern TAG = Pattern.compile("<(/?)([A-Za-z_][\\w-]*)(?=[\\s>/=])");
    private static final Pattern FENCE = Pattern.compile("[ \\t>]*(?:(?:[-*+]|\\d+[.)])[ \\t]+)?(?:(`{3,})[^`\\n]*|(~{3,})[^\\n]*)(?=\\n|\\z)");
    private static final Pattern LIST_ITEM = Pattern.compile("(?:[-*+•·]|\\d+[.)、．]|[（(]\\d+[）)]|[（(]?[一二三四五六七八九十]+[）)、])\\s*");
    private static final Pattern IN_FILE_NAME = Pattern.compile("[）)]?(?:_[\\p{L}\\p{N}]|[/\\\\]|[^\\n，。；、！？|《》“”\"]{0,80}?\\.[A-Za-z][A-Za-z0-9]{1,5}(?![A-Za-z0-9]))");
    private static final Pattern IN_URL = Pattern.compile("(?:://|www\\.|\\]\\()[^\\s，。；、！？《》「」<>\"]*\\z");

    private static final Pattern WEEKDAY = Pattern.compile(ZH_WEEK + "(?<zh>" + ZH_DAY + ")|(?<![A-Za-z])(?<en>" + EN_WEEKDAY + ")");
    /** 日期，不论写法。 */
    private static final String ANY_DATE = "(?:(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?[日号號]|" + ISO + "|(?<![\\d-])" + MONTH_DAY
            + "|(?<mon>" + EN_MONTH + ")\\.? {1,2}(?<den>\\d{1,2})(?:st|nd|rd|th)?(?!\\d)(?:,? {1,2}\\d{4}(?!\\d))?"
            + "|(?<den2>\\d{1,2})(?:st|nd|rd|th)? {1,2}(?<mon2>" + EN_MONTH + ")(?![A-Za-z])(?:,? {1,2}\\d{4}(?!\\d))?)";
    private static final Pattern DATE_BEFORE_WEEKDAY = Pattern.compile(ANY_DATE + "[*_ \\t]{0,4}(?:" + ZH_TIME + ")?[*_ \\t|（(，,、:：]{0,6}(?:是|[为為]|即|is an? |was an? |is |was |falls on )?"
            + "(?:(?:" + ZH_NEAR + "|" + EN_NEAR + ")[，, ]*)?[本下上这這]?\\z");
    private static final Pattern DATE_AFTER_WEEKDAY = Pattern.compile("\\.?[，,]?[*_ \\t|（(]{0,4}(?:the )?" + ANY_DATE);
    /** 省了月份的「25日（周五）」。 */
    private static final Pattern DAY_BEFORE_WEEKDAY = Pattern.compile("(?<!\\d)(?<n>\\d{1,2}) ?(?:[日号號]|st|nd|rd|th)[*_ ]{0,4}[（(，, ]{0,2}\\z");

    private static final Pattern NOTE = Pattern.compile("（(?:按日[历曆]，\\d{4}年\\d{1,2}月\\d{1,2}日是|若指\\d{4}年，[这這]一天是)[周週][一二三四五六日]）"
            + "| \\((?:calendar: [A-Z][a-z]+day, [A-Z][a-z]+ \\d{1,2}, \\d{4}|if this means \\d{4}, that day is a [A-Z][a-z]+day)\\)");

    /** 一句最多看这么长；超过就按这么长算。 */
    private static final int SENTENCE = 400;

    /** 一条注：插在喂进来的文字的哪个位置、说的是哪一天。 */
    record Note(int at, LocalDate date, String text) {}

    private final LocalDate today;
    private final Sources sources;
    /** 到目前为止的全文，{@code released} 之前的已放行。 */
    private final StringBuilder text = new StringBuilder();
    private int released;
    private final List<Note> notes = new ArrayList<>();
    /** 定了还没放出去的注，按位置。 */
    private final TreeMap<Integer, String> waiting = new TreeMap<>();
    /** 注过的「日期 + 写法」上一处到哪里为止。 */
    private final Map<String, Integer> noted = new HashMap<>();

    WeekdayCheck(LocalDate today, Sources sources) {
        this.today = today;
        this.sources = sources;
    }

    // ==================== 入口 ====================

    /** 整段回复加注。模型自写的工具结果与抢答不进聊天流（{@link ModelAuthoredResultFilter}），也不影响这里的判断：与流式结果一致。 */
    public static String annotate(String reply, LocalDate today, Sources sources) {
        if (reply == null || reply.isEmpty()) return reply;
        ModelAuthoredResultFilter filter = new ModelAuthoredResultFilter();
        String kept = filter.feed(reply) + filter.flush();
        StringBuilder out = new StringBuilder(reply);
        List<Note> notes = new ArrayList<>(notes(kept, today, sources));
        notes.sort(java.util.Comparator.comparingInt(Note::at));
        int shift = 0;
        for (Note note : notes) {
            int at = note.at();
            for (int[] dropped : filter.droppedRanges()) if (dropped[0] < at) at += dropped[1] - dropped[0];
            out.insert(at + shift, note.text());
            shift += note.text().length();
        }
        return out.toString();
    }

    static List<Note> notes(String text, LocalDate today, Sources sources) {
        WeekdayCheck check = new WeekdayCheck(today, sources);
        check.feed(text);
        check.flush();
        return check.notes;
    }

    /** 去掉注，还原模型写的原文：要存成文件的、要喂回模型的（免得它把注抄进文档）都用这个。 */
    public static String withoutNotes(String text) {
        return text == null || text.indexOf('（') < 0 && !text.contains(" (") ? text : NOTE.matcher(text).replaceAll("");
    }

    String feed(String token) {
        text.append(token);
        return scan(false);
    }

    /** 不会再有字了（完成、出错、停止）：压着的全部放出。 */
    String flush() {
        return scan(true);
    }

    private String scan(boolean atEnd) {
        StringBuilder out = new StringBuilder();
        while (released < text.length()) {
            if (mayStart(text.charAt(released))) {
                Matcher pair = null;
                Form form = null;
                boolean partial = false;
                for (Form f : FORMS) {
                    Matcher m = f.pattern().matcher(text).region(released, text.length()).useTransparentBounds(true).useAnchoringBounds(false);
                    boolean found = m.lookingAt();
                    partial |= m.hitEnd();
                    if (found && pair == null) {
                        pair = m;
                        form = f;
                    }
                }
                if (partial && !atEnd) break;
                if (pair != null) {
                    if (!decide(pair, form, atEnd)) break;
                    release(out, pair.end());
                    continue;
                }
            }
            release(out, released + 1);
        }
        if (released == text.length()) releaseNote(out);
        return out.toString();
    }

    private void release(StringBuilder out, int to) {
        while (released < to) {
            releaseNote(out);
            out.append(text.charAt(released++));
        }
    }

    private void releaseNote(StringBuilder out) {
        String note = waiting.remove(released);
        if (note != null) out.append(note);
    }

    private static boolean mayStart(char c) {
        return c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || "去今明周週星礼禮".indexOf(c) >= 0;
    }

    // ==================== 按日历核对 ====================

    /** 这一对要不要注。@return false = 要看到本句结束才能定，字还没到齐 */
    private boolean decide(Matcher pair, Form form, boolean atEnd) {
        int at = pair.start();
        boolean englishWeekday = group(pair, "ew") != null || form.english();
        int written = group(pair, "ew") != null ? enWeekday(pair.group("ew")) : englishWeekday ? enWeekday(pair.group("w")) : zhWeekday(pair.group("w"));
        int month = 0, day = 0;
        Integer year = null;
        // 「今年12月24日」
        boolean thisYear = false;
        if (group(pair, "iy") != null) {
            year = num(pair, "iy");
            month = num(pair, "im");
            day = num(pair, "id");
        } else if (group(pair, "xm") != null) {
            month = num(pair, "xm");
            day = num(pair, "xd");
        } else if (group(pair, "mon") != null || group(pair, "mon2") != null) {
            String n = pair.group("mon") != null ? "" : "2";
            month = enMonth(pair.group("mon" + n));
            day = num(pair, "d" + n);
            if (pair.group("y" + n) != null) year = num(pair, "y" + n);
        } else if (group(pair, "m") != null) {
            month = num(pair, "m");
            day = num(pair, "d");
            if (pair.group("y") != null) year = num(pair, "y");
            else if (pair.group("rel") != null) {
                // 「去年 / 明年」从什么时候算起不知道（引文、旧邮件）：不核对
                if (pair.group("rel").charAt(0) != '今') return true;
                thisYear = true;
            }
        } else {
            month = num(pair, "sm");
            day = num(pair, "sd");
        }
        String sameLine = text.substring(lineStart(at), at);
        thisYear |= sameLine.matches(".*[今本]年 ?");
        if (year == null && !thisYear) year = Years.own(sameLine);
        else if (year != null && Years.OWN_UNCONVERTED.matcher(sameLine).find()) return true;
        // 佛历 2568 年、皇纪 2685 年、写错的 0202 年：不是公历年份，没法核对
        if (year != null && (year < 1900 || year > 2100)) return true;
        LocalDate date = year != null ? date(year, month, day) : nearest(month, day, today);
        if (date == null || weekday(date) == written) return true;
        boolean near = near(date);
        if (year == null && !near && rightInAnotherPlausibleYear(date, written)) return true;
        // 1 月 5 日说「今年12月28日」：最近那一次是上一年的，说的不是它
        if (thisYear && date.getYear() != today.getYear()) return true;
        String key = date + "|" + pair.group();
        if (justNoted(key, at)) {
            noted.put(key, pair.end());
            return true;
        }

        int sentenceEnd = sentenceEnd(pair.end(), atEnd);
        if (sentenceEnd < 0) return false;
        int cellEnd = inTableRow(at) ? cellEnd(pair.end(), atEnd) : pair.end();
        if (cellEnd < 0) return false;

        int lineStart = lineStart(at);
        String before = text.substring(lineStart, at);
        if (form.table() && !before.matches(".*\\|[ \\t*_]*")) return true;
        if (form.weekdayFirst() ? weekdayInDoubt(pair, form, before) : DATE_IN_DOUBT.matcher(before).find()) return true;
        if ((group(pair, "xm") != null || group(pair, "iy") != null || group(pair, "sm") != null) && NUMBERED_THING.matcher(before).find()) return true;
        if (breaksStructure(lineStart, before, text.substring(pair.end(), sentenceEnd))) return true;

        int sentenceStart = sentenceStart(at), previousStart = previousSentenceStart(sentenceStart);
        StringBuilder seen = new StringBuilder();
        if (opaque(at, seen)) return true;
        String after = text.substring(pair.end(), sentenceEnd);
        if (JSON_KEY.matcher(before + pair.group() + after).find() || JSON_BLOCK.matcher(seen.substring(seen.lastIndexOf("\n\n") + 1)).lookingAt()) return true;
        if (year == null) {
            String said = near ? scope(seen.toString(), text.substring(Math.max(lineStart, previousStart), at)) : text.substring(previousStart, at);
            if (UNKNOWN_YEAR.matcher(said + "\n" + after).find()) return true;
            Years told = new Years(today);
            told.scan((near ? said : seen) + pair.group() + after);
            sources.scanInto(told, near);
            if (told.unknown) return true;
            for (int y : told.all) {
                // 远档：有别的年份线索就不注
                if (!near && y != date.getYear()) return true;
                LocalDate other = date(y, month, day);
                if (other != null && weekday(other) == written) return true;
            }
        }
        if (rightWeekdayNearby(Math.max(lineStart, previousStart), sentenceEnd, pair, date)) return true;
        noted.put(key, pair.end());

        String note = note(date, year == null, form.english(),
                pair.group().matches("(?s).*[週禮號後這].*"));
        int place = cellEnd > pair.end() || inTableRow(at) ? cellEnd : place(lineStart, pair.end(), sentenceEnd);
        notes.add(new Note(place, date, note));
        waiting.merge(place, note, String::concat);
        return true;
    }

    /** 每一处写错的都注；只有同一行里紧挨着、照样重复的写法不再注。 */
    private boolean justNoted(String key, int at) {
        Integer end = noted.get(key);
        return end != null && at - end <= 40 && text.substring(end, at).indexOf('\n') < 0;
    }

    /** 离今天最近的那一次在这个窗口里：临近的开庭与期限。 */
    private boolean near(LocalDate date) {
        return !date.isBefore(today.minusDays(7)) && !date.isAfter(today.plusDays(60));
    }

    /** # 标题、**单独一行的粗体**、没有标点的短行。 */
    private static final Pattern HEADING = Pattern.compile("#{1,6} .*|\\*\\*[^*]+\\*\\*[:：]?|[^。.，,;；!！?？…|]{1,24}");
    private static final Pattern LEAD_IN = Pattern.compile("(?i).*(?:[:：]|(?:以下|如下|下列|below|following)[^。.]{0,20}[。.]?)[*_]*");

    /**
     * 近档：前文里确实在说这个日期的那几处——本句与同段紧挨着的前一句、同一个列表项、同一个表格行与表头，
     * 上面紧挨着的引出句（冒号、「如下」，或中间没有空行的那一行）、上级列表项、标题。隔了段落的不算。
     *
     * @param before 到这一对为止的正文（代码、标签已去掉）
     * @param sentences 本段里的本句与前一句
     */
    private static String scope(String before, String sentences) {
        String[] lines = before.split("\n", -1);
        int i = lines.length - 1;
        String current = lines[i];
        boolean item = isItem(current), row = isRow(current);
        Deque<String> out = new ArrayDeque<>(List.of(item || row ? current : sentences));
        int indent = indent(current);
        for (i--; i >= 0; i--) {
            String line = lines[i], bare = line.strip();
            if (bare.isEmpty()) continue;
            if (row && isRow(line)) {
                // 表头是最上面那一行
                if (i == 0 || !isRow(lines[i - 1])) out.push(line);
                continue;
            }
            if (item && isItem(line)) {
                if (indent(line) >= indent) continue;
                indent = indent(line);
                out.push(line);
                continue;
            }
            // 上一个列表项折下来的行
            if (item && indent(line) > indent) continue;
            if (!isHeading(line)) {
                if (!lines[i + 1].isBlank() || LEAD_IN.matcher(bare).matches()) out.push(line);
                else break;
                // 引出句上面只再看紧挨着的标题
                while (--i >= 0 && lines[i].isBlank()) { }
            }
            for (; i >= 0 && (lines[i].isBlank() || isHeading(lines[i])); i--) out.push(lines[i]);
            break;
        }
        return String.join("\n", out);
    }

    private static boolean isHeading(String line) {
        return HEADING.matcher(line.strip()).matches() && !isItem(line) && !isRow(line);
    }

    private static boolean isItem(String line) {
        return LIST_ITEM.matcher(line.replaceFirst("^[\\s>*_]*(?=[^\\s>*_]|[*] )", "")).lookingAt();
    }

    private static boolean isRow(String line) {
        return line.replaceFirst("^[\\s>]*", "").startsWith("|");
    }

    private static int indent(String line) {
        return line.length() - line.stripLeading().length();
    }

    private static String note(LocalDate date, boolean assumed, boolean english, boolean traditional) {
        if (english) {
            String day = date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
            String monthDay = date.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + date.getDayOfMonth() + ", ";
            return assumed ? " (if this means " + date.getYear() + ", that day is a " + day + ")"
                    : " (calendar: " + day + ", " + monthDay + date.getYear() + ")";
        }
        String day = (traditional ? "週" : "周") + "一二三四五六日".charAt(weekday(date) - 1);
        return assumed ? "（若指" + date.getYear() + "年，" + (traditional ? "這" : "这") + "一天是" + day + "）"
                : "（按日" + (traditional ? "曆" : "历") + "，" + date.getYear() + "年" + date.getMonthValue() + "月" + date.getDayOfMonth() + "日是" + day + "）";
    }

    /**
     * 没写年份、离今天又远（对照表之外）：「最近那一次」在半年前后会翻到另一年，按今年是对的也算对；
     * 隔了四个月以上，前一次与后一次都说得通（「6月24日到期」说的是下一次），哪一次对都算对。
     */
    private boolean rightInAnotherPlausibleYear(LocalDate nearest, int written) {
        if (DateContext.inTable(nearest, today)) return false;
        int month = nearest.getMonthValue(), day = nearest.getDayOfMonth();
        List<Integer> years = new ArrayList<>(List.of(today.getYear()));
        long away = ChronoUnit.DAYS.between(today, nearest);
        int step = month == 2 && day == 29 ? 4 : 1;
        if (Math.abs(away) > 120) years.add(nearest.getYear() + (away > 0 ? -step : step));
        return years.stream().map(y -> date(y, month, day)).anyMatch(d -> d != null && weekday(d) == written);
    }

    /** 离今天最近的那个「M 月 D 日」；不存在的日期返回 null。2 月 29 日找最近的闰年。 */
    static LocalDate nearest(int month, int day, LocalDate today) {
        LocalDate best = null;
        for (int y = today.getYear() - 4; y <= today.getYear() + 4; y++) {
            LocalDate d = date(y, month, day);
            if (d != null && (best == null || Math.abs(ChronoUnit.DAYS.between(today, d)) < Math.abs(ChronoUnit.DAYS.between(today, best)))) best = d;
        }
        return best;
    }

    private static LocalDate date(int year, int month, int day) {
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException e) {
            return null;
        }
    }

    // ==================== 是哪一年 ====================

    /**
     * 一段文字里出现过的年份，各种写法。只用来决定「不注」。总规则：<b>有任何可能是别的年份的东西就不注</b>，拿不准的一律算年份；
     * 只有明确是数量、金额、编号的（{@link #aCount}），与带括号的案号、文号、引证里的（{@link #CITATION}）不算。
     */
    private static final class Years {
        private static final String ZH_DIGITS = "〇一二三四五六七八九";
        private static final String ZH_MONTH = "(?:\\d{1,2}|[一二三四五六七八九十正冬腊]{1,3}) ?月";
        private static final String MM = "(?:0[1-9]|1[0-2])", DD = "(?:0[1-9]|[12]\\d|3[01])", ANY_CASE_MONTH = "(?i:" + EN_MONTH + ")";
        private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?<y>(?:19|20)\\d{2}|2100)(?!\\d)|(?<!\\d)\\d{1,2}[./-]\\d{1,2}[./-](?<dmy>(?:19|20)\\d{2})(?!\\d)"
                + "|(?<!\\d)(?<c>(?:19|20)\\d{2})" + MM + DD + "(?:\\d{4}|\\d{6})?(?!\\d)|(?<!\\d)(?:" + DD + MM + "|" + MM + DD + ")(?<c2>(?:19|20)\\d{2})(?!\\d)");
        private static final String Y = "(?:19|20)\\d{2}", NUMBER = "第? ?\\d[\\d、,至~ -]{0,30}[号號](?![楼樓院店库庫仓倉门門])";
        /** 法院代字 …… 案件类型字 …… 编号，直到「号」：京01民初1234号、最高法民再12号、京0105民诉前调1234号、京01民初字第1234号。 */
        private static final String COURT_CASE = "(?:[京津沪滬渝冀晋晉蒙辽遼吉黑苏蘇浙皖闽閩赣贛鲁魯豫鄂湘粤粵桂琼瓊川贵貴云雲藏陕陝甘青宁寧新兵军軍港澳台]|最高[法检檢])"
                + "[\\p{IsHan}\\d ×xX*]{0,14}?[初终終再执執破特辖轄申监監调調保催清赔賠抗异異复復恢认認协協撤他仲确確更] ?字? ?(?:" + NUMBER + "|\\d{1,6}(?!\\d| ?\\p{IsHan}))";
        private static final String NEUTRAL_COURT = "(?:(?:EW|UK|SG|HK|NZ|IE|CS|NSW|VS|QC|WAS)[A-Z]{1,5}|HCA|FCA(?:FC)?|SC[CR]|WLR|AC|QB|KB|Ch|SLR|MLJ|IRLR|BCLC|All ER|Lloyd's Rep)";
        /**
         * 案号、文号、判例引证、版权与版本号里的年份：诉讼案件里几乎每段都有，说的不是这个日期是哪一年，整段不看。
         * （2025）京01民初1234号、京仲裁字（2025）第0012号、法释〔2020〕17号、No. 2025-CV-1234、[2025] EWHC 123、2025 WL 12345、(9th Cir. 2025)、©2025、2025版、V2025。
         * 结构必须齐全：「台账（2025）三期3号楼」「No. 2025 payments」里的是真年份。
         */
        private static final Pattern CITATION = Pattern.compile("[\\[(〔【]" + Y + "[\\])〕】] ?(?:" + COURT_CASE + "|[\\p{IsHan}\\d]{1,15}字" + NUMBER + ")"
                + "|(?:(?<=[字发發释釋函办辦令规規文])\\(" + Y + "\\)|[\\[〔]" + Y + "[\\]〕]) ?" + NUMBER
                + "|(?i:\\bnos?\\.?) ?:? ?" + Y + "-(?:[A-Za-z]{1,6}-)?\\d{3,8}(?![\\d-])|\\b" + Y + "-(?!" + ANY_CASE_MONTH + "-)[A-Za-z]{1,6}-\\d+"
                + "|[\\[(]" + Y + "[\\])] (?:\\d{1,3} )?" + NEUTRAL_COURT + "(?: (?:\\([A-Za-z]+\\)|[A-Z][a-z]+))? \\d+"
                + "|\\b" + Y + " (?:WL|[A-Z][\\w. ]{0,20}LEXIS) \\d+|\\([^()\\n]{0,40}(?:Cir\\.|Ct\\.|App\\.|\\bD\\. ?(?:[A-Z][a-z]*\\. ?){1,3}) ?" + Y + "\\)"
                + "|(?:©|(?i:\\bcopyright)) ?(?:© ?)?" + Y + "(?: ?[-–] ?" + Y + ")?|" + Y + " ?版(?![权權面])|(?<![A-Za-z])[Vv]\\.?" + Y + "(?!\\d)");

        /** 前面是货币符号、「共」「第」：后面是什么都是数量。 */
        private static final Pattern A_COUNT_BEFORE = Pattern.compile("(?:[¥$€£第]|(?<!公)共|(?i:\\ba total of)) ?\\z");
        /** 币种、房间：后面没有再跟名词才是数量（「USD 2025 payments」是年份）。 */
        private static final Pattern A_CODE_BEFORE = Pattern.compile("(?i)(?:(?:人民[币幣]|\\b(?:rmb|cny|usd|hkd|eur)) ?|(?:房间|房間|房号|房號|会议室|會議室|\\b(?:room|suite))[: ]{0,2})\\z");
        private static final Pattern A_NOUN_AFTER = Pattern.compile(" ?(?:(?![元万萬亿億块塊号號室])\\p{IsHan}|[QH]\\d|[A-Za-z]{2,}[^s\\W]s\\b)");
        private static final Pattern A_PRICE_BEFORE = Pattern.compile("(?:[价價费費]|金[额額]|[合共]计|工[资資]|租金|利息|本金|余[额額]) ?(?:[为為是:] ?)?\\z");
        private static final Pattern A_PRICE_AFTER = Pattern.compile("\\.\\d{1,2}(?![.\\d]| ?[-~–至到])");
        private static final String NO_HAN = "(?!\\p{IsHan})", PEOPLE = "(?:[员員職职]工|工人|股[东東](?![大会會])|[学學]生|代表|[原被]告|[债債][权權]人|[业業]主|用[户戶]|客[户戶]|律[师師])";
        /** 后面是量词或单位，而且不是「元旦」「万科」「个税」「股权」这类词的头一个字：量词后面要么没有汉字，要么是列明的几个。 */
        private static final Pattern A_COUNT_AFTER = Pattern.compile("(?i)\\.(?!(?:0?[1-9]|1[0-2])(?!\\d))\\d|\\.\\d{1,2} ?[元万萬亿億块塊%]"
                + "| ?(?:%|元(?:" + NO_HAN + "|整|人民[币幣]|以[上下内內]|左右|[的每])|[万萬亿億](?:" + NO_HAN + "|[元块塊股]|人(?!民)|[美港欧歐]元|人民[币幣])|[块塊](?:" + NO_HAN + "|[钱錢])"
                + "|[名位](?:" + NO_HAN + "|" + PEOPLE + ")|[个個](?:" + NO_HAN + "|工[时時]|工作日|小[时時]|文件)|人(?:" + NO_HAN + "|[参參]加|到[场場]|次)|件(?!套)|份(?![额額子])|[辆輛]"
                + "|股(?:" + NO_HAN + "|股票|股份|普通股)|字(?:" + NO_HAN + "|以[上下内內]|左右)|[页頁](?:" + NO_HAN + "|[纸紙材])|[号號](?:" + NO_HAN + "|[楼樓室房])|[条條](?:" + NO_HAN + "|[记記][录錄])"
                + "|平(?:方|米)|[米室户戶台臺套张張次家天项項吨噸]" + NO_HAN + "|公[里斤]" + NO_HAN
                + "|(?:yuan|rmb|cny|usd|hkd|sqm|km|kg)\\b(?= ?(?:[^\\w ]|of\\b|was\\b|were\\b|is\\b|\\z)))");

        /** 两位年份，解得出是哪一年的。 */
        private static final Pattern SHORT = Pattern.compile("(?i:\\b[FC]Y) ?['’]?(?<a>\\d{2})(?!\\d)(?:[/-](?<a2>\\d{2})(?!\\d))?|(?<![\\w'’])['’](?<b>\\d{2})(?![\\w'’])"
                + "|(?<!\\d)(?<c>\\d{2}) ?[财財]?年(?!(?:多|半|[来來])?[以之]?[前后後])"
                // 24-Dec-25、24 Dec 25、24DEC25；Dec-25、Dec'25；Dec 24, 25
                + "|(?<!\\w)(?<d0>\\d{1,2})(?:st|nd|rd|th)?[ ./-]{0,2}" + ANY_CASE_MONTH + "\\.?[ ,./'’-]{0,2}(?<d>\\d{2})(?![\\d:]| ?[ap]\\.?m\\b)"
                + "|(?<![A-Za-z])" + ANY_CASE_MONTH + "[-'’]?(?<e>\\d{2})(?![\\d:])"
                + "|(?<![A-Za-z])" + ANY_CASE_MONTH + "\\.? \\d{1,2}(?:st|nd|rd|th)?,? ['’]?(?<f>\\d{2})(?![\\d:]| ?(?:and\\b|[&,(–-]|[ap]\\.?m\\b))"
                // 4Q25、Q4 25、Q4'25、25Q4
                + "|(?i:(?<!\\w)(?:[1-4]Q|[12]H|Q[1-4]|H[12]))[ /'’-]{0,2}(?<g>\\d{2})(?!\\d)|(?<!\\w)(?<h>\\d{2}) ?(?i:Q[1-4]|H[12])(?!\\d)");
        /** 24.12.25、12-24-25、25/12/24：哪一段是年份看月日排不排得开；251224 连写。 */
        private static final Pattern THREE_NUMBERS = Pattern.compile("(?<![\\d./-])(\\d{1,2})([-./])(\\d{1,2})\\2(\\d{1,2})(?!\\d|[./-]\\d)");
        private static final Pattern SIX_DIGITS = Pattern.compile("(?<!\\d)(\\d{2})(\\d{2})(\\d{2})(?!\\d)");
        /** 2024/25、2024-25。 */
        private static final Pattern YEAR_SPAN = Pattern.compile("(?<!\\d)" + "(?:19|20)(\\d{2})[/-](\\d{2})(?!\\d|[/-]\\d)");
        private static final Pattern ZH = Pattern.compile("[一二][" + ZH_DIGITS + "]{3}(?=年)");
        private static final Pattern ERA = Pattern.compile("(?<era>民[国國]|令和|平成|昭和|大正|明治) ?(?<n>\\d{1,3}|元|[" + ZH_DIGITS + "十百]{1,5}) ?(?:年|[./-]\\d)"
                + "|(?i:\\b(?<en>reiwa|heisei|showa|minguo|roc) ?(?<n2>\\d{1,3})\\b)|(?<![A-Za-z])(?<r>[RHS])(?<n3>\\d{1,2})(?:年|[./]\\d{1,2}[./]\\d)"
                + "|(?<!\\d)(?<roc>1[0-2]\\d) ?年 ?" + ZH_MONTH);
        private static final Map<Character, Integer> ERA_BASE = Map.ofEntries(Map.entry('民', 1911), Map.entry('令', 2018), Map.entry('平', 1988), Map.entry('昭', 1925),
                Map.entry('大', 1911), Map.entry('明', 1867), Map.entry('r', 2018), Map.entry('h', 1988), Map.entry('s', 1925), Map.entry('m', 1911));
        private static final Pattern CYCLE = Pattern.compile("([甲乙丙丁戊己庚辛壬癸])([子丑寅卯辰巳午未申酉戌亥])年");
        private static final List<String> EN_ONES = List.of("one", "two", "three", "four", "five", "six", "seven", "eight", "nine");
        private static final Pattern EN = Pattern.compile("(?i)\\b(?:twenty|two thousand(?: and)?)[- ]twenty(?:[- ](" + String.join("|", EN_ONES) + "))?\\b");
        private static final String UNCONVERTED_ERA = "(?:[佛回伊泰][历曆]|伊斯[兰蘭][历曆]|希伯[来來][历曆]|波斯[历曆]|檀[纪紀君]|皇[纪紀])";
        /** 佛历、回历这类换算不了的。 */
        private static final Pattern UNCONVERTED = Pattern.compile(UNCONVERTED_ERA + "|(?<!\\d)2[45]\\d{2} ?年|(?i:\\b(?:buddhist era|hijri)\\b)|\\b(?:B\\.?E|A\\.?H)\\.? ?\\d{4}\\b|\\b\\d{4} ?(?:B\\.?E|A\\.?H)\\b");
        private static final String N = "(?:\\d{1,3}|[一二两兩三四五六七八九十百几幾数數多]{1,3})";
        /**
         * 「去年」「明年」「N 年前」这些：说的是别的年份。从什么时候算起（旧邮件里的「去年」）不知道，一律当算不出是哪一年，不注。
         * 前面排除的字是「说明年度」「以上年限」「日历年」这类碰巧连在一起的。
         */
        private static final Pattern RELATIVE = Pattern.compile("去年|去[岁歲]|(?<![以马馬网網线線])上一?[个個]?(?:[财財][政务務]?|[会會][计計])?年|(?<![提目])前一?[个個]?(?:[财財][政务務]?|[会會][计計])?年"
                + "|往年|(?<![日农農公阴陰旧舊西])[历歷]年|(?<![说說声聲证證表注标標载載写寫查申阐闡指])明年|(?<![以然最售今随隨先])[后後]年|(?<![\\d一二三四五六七八九十每首本上下此这這该該两兩多几幾])次年|翌年"
                + "|(?<![以近年])[来來]年|(?<![以线線旗])下一?[个個]?(?:[财財][政务務]?|[会會][计計])?年(?![轻輕])|(?<![应應相])[那当當]年"
                + "|(?<!\\d)" + N + " ?年(?:多|半|[来來])?[以之]?前|近的? ?" + N + "? ?年|(?:[过過]去|前)的? ?" + N + " ?年"
                + "|(?i:\\b(?:last|previous|prior|preceding|past|earlier|recent|next|following|coming|subsequent|upcoming)[- ](?:\\w+[- ])?years?\\b|\\byears? (?:or (?:so|two|more) )?(?:ago|earlier|before|prior|back)\\b"
                + "|\\byear-ago\\b|\\bthe year after\\b|\\bthat year\\b|\\b(?:last|next) (?:" + EN_MONTH + "|christmas|new year|spring|summer|autumn|fall|winter)\\b)");
        private static final Pattern MONTHS_AGO = Pattern.compile("(?<!\\d)(?:(?<n>\\d{1,3})|(?<z>[一二两兩三四五六七八九十]{1,3})) ?[个個]多?月(?:多|[来來])?[以之]?前|(?<h>半年)(?:多|[来來])?[以之]?前|(?:近|[过過]去)的? ?(?<n2>\\d{1,3}) ?[个個]月"
                + "|(?i:\\b(?:(?<n3>\\d{1,3})|(?<w>an?|" + String.join("|", EN_ONES) + ")|(?<big>ten|eleven|twelve|eighteen|twenty(?:[- ]four)?)) months? (?:ago|earlier|before|prior|back)\\b"
                + "|\\b(?:last|past|previous|prior|trailing) (?:(?<n4>\\d{1,3})|(?<big2>ten|eleven|twelve|eighteen|twenty[- ]four)) months\\b)");
        /** 「两年后」：从今天算、算得出。 */
        private static final Pattern YEARS_LATER = Pattern.compile("(?<!\\d)(?:(?<n>\\d{1,2})|(?<z>[一二两兩三四五六七八九十])) ?年[后後]|(?i:\\b(?:(?<n2>\\d{1,2})|(?<w>an?|" + String.join("|", EN_ONES) + ")) years? (?:later|after))");
        private static final Pattern THIS_YEAR = Pattern.compile("今年|本年|(?i:\\bthis year\\b)");

        final LocalDate today;
        final Set<Integer> all = new HashSet<>();
        /** 有别的年份，算不出是哪一年。 */
        boolean unknown;

        Years(LocalDate today) {
            this.today = today;
        }

        void scan(String raw) {
            String s = CITATION.matcher(Normalizer.normalize(raw, Normalizer.Form.NFKC)).replaceAll(" ");
            int now = today.getYear();
            for (Matcher m = YEAR.matcher(s); m.find(); ) {
                if (m.group("y") == null) all.add(num(m, m.group("c") != null ? "c" : m.group("c2") != null ? "c2" : "dmy"));
                else if (!aCount(s, m.start(), m.end())) all.add(num(m, "y"));
            }
            for (Matcher m = SHORT.matcher(s); m.find(); ) {
                for (String group : List.of("a", "a2", "b", "c", "d", "e", "f", "g", "h")) if (m.group(group) != null) all.add(century(num(m, group)));
            }
            for (Matcher m = YEAR_SPAN.matcher(s); m.find(); ) {
                if (Integer.parseInt(m.group(2)) == (Integer.parseInt(m.group(1)) + 1) % 100) all.add(century(Integer.parseInt(m.group(2))));
            }
            for (Matcher m = THREE_NUMBERS.matcher(s); m.find(); ) unknown |= threeNumbers(m.group(1), m.group(3), m.group(4));
            // 连写的六位数可能只是个金额：两种读法都加进候选就够了，不当成「算不出」
            for (Matcher m = SIX_DIGITS.matcher(s); m.find(); ) threeNumbers(m.group(1), m.group(2), m.group(3));
            StringBuilder digits = new StringBuilder(s);
            plainDigits(digits);
            for (Matcher m = ZH.matcher(digits); m.find(); ) all.add(zhNumber(m.group()));
            for (Matcher m = ERA.matcher(digits); m.find(); ) {
                all.add(m.group("roc") != null ? 1911 + num(m, "roc") : eraYear(m));
            }
            for (Matcher m = CYCLE.matcher(s); m.find(); ) {
                for (int y = now - 30; y < now + 30; y++) {
                    if ((y + 6) % 10 == "甲乙丙丁戊己庚辛壬癸".indexOf(m.group(1)) && (y + 8) % 12 == "子丑寅卯辰巳午未申酉戌亥".indexOf(m.group(2))) all.add(y);
                }
            }
            for (Matcher m = EN.matcher(s); m.find(); ) all.add(2020 + (m.group(1) == null ? 0 : 1 + EN_ONES.indexOf(m.group(1).toLowerCase(Locale.ROOT))));
            for (Matcher m = YEARS_LATER.matcher(s); m.find(); ) {
                String n = m.group("n") != null ? m.group("n") : m.group("n2");
                all.add(now + (n != null ? Integer.parseInt(n) : m.group("z") != null ? zhNumber(m.group("z").replaceAll("[两兩]", "二"))
                        : Math.max(1, 1 + EN_ONES.indexOf(m.group("w").toLowerCase(Locale.ROOT)))));
            }
            if (THIS_YEAR.matcher(s).find()) all.add(now);
            for (Matcher m = MONTHS_AGO.matcher(s); m.find(); ) {
                String n = m.group("n") != null ? m.group("n") : m.group("n2") != null ? m.group("n2") : m.group("n3") != null ? m.group("n3") : m.group("n4");
                int months = n != null ? Integer.parseInt(n) : m.group("z") != null ? zhNumber(m.group("z").replaceAll("[两兩]", "二")) : m.group("h") != null ? 6
                        : m.group("w") != null ? Math.max(1, 1 + EN_ONES.indexOf(m.group("w").toLowerCase(Locale.ROOT))) : 12;
                unknown |= months >= 10 || today.minusMonths(months).getYear() != now;
            }
            unknown |= RELATIVE.matcher(s).find();
            unknown |= UNCONVERTED.matcher(s).find();
        }

        /** 这个四位数明确是数量、金额、编号，不是年份。 */
        private static boolean aCount(String s, int start, int end) {
            if (s.startsWith("年", end) || s.startsWith(" 年", end)) return false;
            String before = s.substring(Math.max(0, start - 14), start);
            return A_COUNT_BEFORE.matcher(before).find() || at(A_COUNT_AFTER, s, end) || A_CODE_BEFORE.matcher(before).find() && !at(A_NOUN_AFTER, s, end)
                    || A_PRICE_BEFORE.matcher(before).find() && at(A_PRICE_AFTER, s, end);
        }

        private static boolean at(Pattern pattern, String s, int from) {
            return pattern.matcher(s).region(from, s.length()).lookingAt();
        }

        /** 三段数字里哪一段是年份：排得开的都加进候选。@return 不止一种排法 */
        private boolean threeNumbers(String a, String b, String c) {
            int first = Integer.parseInt(a), middle = Integer.parseInt(b), last = Integer.parseInt(c);
            boolean yearFirst = a.length() == 2 && monthAndDay(middle, last), yearLast = c.length() == 2 && (monthAndDay(first, middle) || monthAndDay(middle, first));
            if (yearFirst) all.add(century(first));
            if (yearLast) all.add(century(last));
            return yearFirst && yearLast && first != last;
        }

        private static boolean monthAndDay(int month, int day) {
            return month >= 1 && month <= 12 && day >= 1 && day <= 31;
        }

        private static int century(int twoDigits) {
            return (twoDigits < 60 ? 2000 : 1900) + twoDigits;
        }

        private static void plainDigits(StringBuilder s) {
            for (int i = 0; i < s.length(); i++) {
                int at = "零○壹贰貳叁叄參肆伍陆陸柒捌玖".indexOf(s.charAt(i));
                if (at >= 0) s.setCharAt(i, "〇〇一二二三三三四五六六七八九".charAt(at));
            }
        }

        private static int eraYear(Matcher m) {
            char era = (m.group("era") != null ? m.group("era") : m.group("en") != null ? m.group("en").toLowerCase(Locale.ROOT).replace("roc", "minguo")
                    : m.group("r").toLowerCase(Locale.ROOT)).charAt(0);
            String n = m.group("n") != null ? m.group("n") : m.group("n2") != null ? m.group("n2") : m.group("n3");
            return ERA_BASE.get(era) + (n.equals("元") ? 1 : Character.isDigit(n.charAt(0)) ? Integer.parseInt(n) : zhNumber(n));
        }

        private static final Pattern OWN_YEAR = Pattern.compile("(?<!\\d)(?:(?<y>(?:19|20)\\d{2})|(?<roc>1[0-2]\\d)|(?<yy>\\d{2})) ?年 ?\\z|(?<zh>[一二][" + ZH_DIGITS + "]{3})年 ?\\z");
        private static final Pattern OWN_UNCONVERTED = Pattern.compile("(?:" + UNCONVERTED_ERA + "|民[国國])[）) ]{0,2}\\z");

        /**
         * 紧挨在「12月24日」前面的年份，换算成公历：民国114年、令和7年、25年、二〇二五年。
         *
         * @return 没有返回 null；换算不了的（乙巳年、每年、皇纪……）返回 0
         */
        static Integer own(String before) {
            StringBuilder s = new StringBuilder(Normalizer.normalize(before, Normalizer.Form.NFKC));
            plainDigits(s);
            if (!s.toString().matches("(?s).*年 ?") || s.toString().matches("(?s).*[今本]年 ?")) return null;
            for (Matcher m = ERA.matcher(s); m.find(); ) if (m.group("roc") == null && s.substring(m.end()).isBlank()) return eraYear(m);
            Matcher m = OWN_YEAR.matcher(s);
            if (!m.find() || OWN_UNCONVERTED.matcher(s.substring(0, m.start())).find()) return 0;
            return m.group("y") != null ? num(m, "y") : m.group("roc") != null ? 1911 + num(m, "roc") : m.group("yy") != null ? century(num(m, "yy")) : zhNumber(m.group("zh"));
        }

        /** 一一四、一百一十四、十四。 */
        private static int zhNumber(String s) {
            int total = 0, digit = 0;
            for (char c : s.toCharArray()) {
                if (c == '百' || c == '十') {
                    total += Math.max(digit, 1) * (c == '百' ? 100 : 10);
                    digit = 0;
                } else digit = digit * 10 + ZH_DIGITS.indexOf(c);
            }
            return total + digit;
        }
    }

    /**
     * 用户的话与工具结果里出现过的年份，同一个月日的、别处的都算。用到时才扫一遍。
     * 这次请求带着的几条用户消息都看：追问「再按金额排一下」时，年份在上一问里。用户自己的话与机器塞进来的分开记：近档只看前者。
     */
    public static final class Sources {
        public static final Sources NONE = new Sources(List.of());

        /** 编排器塞进用户消息里的：文本协议的工具结果、内部提醒。 */
        private static final Pattern MACHINE_MESSAGE = Pattern.compile("\\s*(?:\\[(?:Tool Execution Result|System |系统)|【系统)");
        /** 用户那句话后面附的提醒与附件清单（带着文件名）。 */
        private static final Pattern MACHINE_TAIL = Pattern.compile("\\n+(?:\\[(?:系统|System |Interaction contract|交互约定|Attachment scope|Historical attachments|Attached to this message|随这条消息)|【系统)");

        private final List<ChatMessage> messages;
        private Years userYears, everything;

        private Sources(List<ChatMessage> messages) {
            this.messages = messages;
        }

        public static Sources of(List<ChatMessage> messages) {
            return new Sources(new ArrayList<>(messages));
        }

        /** @param userOnly 只看用户自己的话；false = 连工具结果一起 */
        private synchronized void scanInto(Years told, boolean userOnly) {
            if (messages.isEmpty()) return;
            read(told.today);
            Years years = userOnly ? userYears : everything;
            told.all.addAll(years.all);
            told.unknown |= years.unknown;
        }

        private void read(LocalDate today) {
            if (userYears != null) return;
            userYears = new Years(today);
            everything = new Years(today);
            for (ChatMessage message : messages) {
                if (message instanceof ToolExecutionResultMessage result) {
                    if (result.text() != null) everything.scan(result.text());
                } else if (message instanceof UserMessage input) {
                    for (var content : input.contents()) {
                        if (!(content instanceof TextContent text)) continue;
                        everything.scan(text.text());
                        if (MACHINE_MESSAGE.matcher(text.text()).lookingAt()) continue;
                        userYears.scan(MACHINE_TAIL.split(text.text(), 2)[0]);
                    }
                }
            }
        }

    }

    // ==================== 该不该注 ====================

    private static boolean weekdayInDoubt(Matcher pair, Form form, String before) {
        if (!form.english()) return ZH_WEEKDAY_IN_DOUBT.matcher(before).find();
        return EN_WEEKDAY_IN_DOUBT.matcher(before).find()
                || !pair.group("w").endsWith("day") && !ABBREVIATED_WEEKDAY_BEFORE.matcher(before).find();
    }

    /** 网址、链接文字、文件名、标签属性、缩进的代码行。 */
    private boolean breaksStructure(int lineStart, String before, String after) {
        if (IN_URL.matcher(before).find() || IN_FILE_NAME.matcher(after).lookingAt()) return true;
        if (before.lastIndexOf('[') > before.lastIndexOf(']') || before.matches(".*<[A-Za-z/][^<>]*")) return true;
        return (text.indexOf("    ", lineStart) == lineStart || text.charAt(lineStart) == '\t')
                && !LIST_ITEM.matcher(before.strip()).lookingAt();
    }

    private static final Pattern CORRECTION = Pattern.compile("(?i)实际|實際|应[为為是]|應[为為是]|不是|而是|有[误誤]|[错錯]|更正|\\b(?:but|actually|not|should|incorrect|wrong)\\b");

    /**
     * 同一段里前一句或本句已经写着这一天正确的星期（跟着别的日期的不算）：模型自己指出来了。
     * 只是另一处又成对写了一遍（「周四（25日）开庭，周五（25日）交接」）、没有纠正的话，不算指出。
     */
    private boolean rightWeekdayNearby(int from, int to, Matcher pair, LocalDate date) {
        String window = text.substring(from, to);
        for (Matcher m = WEEKDAY.matcher(window); m.find(); ) {
            int at = from + m.start();
            if (at >= pair.start() && at < pair.end() || weekdayOf(m) != weekday(date)) continue;
            if (IN_PARENTHESES.matcher(window.substring(0, m.end())).find() || BEFORE_PARENTHESES.matcher(window).region(m.end(), window.length()).lookingAt()) {
                if (!CORRECTION.matcher(window).find()) continue;
            }
            String before = window.substring(Math.max(0, m.start() - 60), m.start());
            Matcher other = DATE_BEFORE_WEEKDAY.matcher(before);
            if (!other.find()) {
                Matcher day = DAY_BEFORE_WEEKDAY.matcher(before);
                if (day.find()) {
                    if (num(day, "n") == date.getDayOfMonth()) return true;
                    continue;
                }
                other = DATE_AFTER_WEEKDAY.matcher(window).region(m.end(), window.length());
                if (!other.lookingAt()) return true;
            }
            if (monthDay(other) == date.getMonthValue() * 100 + date.getDayOfMonth()) return true;
        }
        return false;
    }

    private static final Pattern IN_PARENTHESES = Pattern.compile("(?:[日号號]|\\d)(?:st|nd|rd|th)?[*_ ]{0,4}[（(] ?[^（）()\\n]{0,8}\\z");
    private static final Pattern BEFORE_PARENTHESES = Pattern.compile("[*_ ]{0,4}[（(] ?\\d{1,2}");

    private static int monthDay(Matcher m) {
        if (m.group("m") != null) return num(m, "m") * 100 + num(m, "d");
        if (m.group("iy") != null) return num(m, "im") * 100 + num(m, "id");
        if (m.group("xm") != null) return num(m, "xm") * 100 + num(m, "xd");
        return m.group("mon") != null ? enMonth(m.group("mon")) * 100 + num(m, "den") : enMonth(m.group("mon2")) * 100 + num(m, "den2");
    }

    /**
     * 从文首走到 {@code at}：在代码里、不是正文的标签里返回 true。
     *
     * @param seen 收走过的正文，给年份判断用
     */
    private boolean opaque(int at, StringBuilder seen) {
        boolean lineStart = true;
        for (int i = 0; i < at; ) {
            char c = text.charAt(i);
            int next = i + 1;
            boolean tagged = false;
            if (lineStart && (c == '`' || c == '~' || c == ' ' || c == '\t' || c == '>' || c == '-' || c == '*' || c == '+' || c >= '0' && c <= '9')) {
                Matcher fence = FENCE.matcher(text).region(i, text.length());
                if (fence.lookingAt()) {
                    Matcher close = Pattern.compile("\\n[ \\t>]*" + (fence.group(1) != null ? fence.group(1) : fence.group(2)) + "+[ \\t]*(?=\\n|\\z|<)").matcher(text);
                    if (!close.find(fence.end()) || close.end() > at) return true;
                    i = close.end();
                    continue;
                }
            }
            if (c == '<') {
                if (text.charAt(i + 1) == '｜' || text.charAt(i + 1) == '|') return true;
                Matcher tag = TAG.matcher(text).region(i, text.length()).useTransparentBounds(true);
                if (tag.lookingAt()) {
                    String name = tag.group(2).toLowerCase(Locale.ROOT);
                    int end = text.indexOf(">", i);
                    if (end < 0 || end >= at) return true;
                    next = end + 1;
                    if (tag.group(1).isEmpty() && !PROSE_TAGS.contains(name) && !TEXT_TAGS.contains(name) && text.charAt(end - 1) != '/') {
                        int close = text.indexOf("</" + tag.group(2) + ">", i);
                        if (close < 0 || close >= at) return true;
                        next = close + tag.group(2).length() + 3;
                    }
                    tagged = true;
                }
            } else if (c == '`') {
                int run = run(i);
                int close = i + run;
                while (close < at && !(text.charAt(close) == '`' && run(close) == run)) close += text.charAt(close) == '`' ? run(close) : 1;
                int blank = text.indexOf("\n\n", i);
                if (close < at) next = close + run;
                else if (blank < 0 || blank >= at) return true;
                else next = i + run;
            }
            if (!tagged) seen.append(text, i, next);
            lineStart = tagged || c == '\n';
            i = next;
        }
        return false;
    }

    private int run(int at) {
        int end = at;
        while (end < text.length() && text.charAt(end) == '`') end++;
        return end - at;
    }

    // ==================== 注放在哪里 ====================

    private static final String OPENERS = "“‘「『《〈«（(", CLOSERS = "”’」』》〉»）)";

    /** 紧跟在这一对后面；在引号、书名号、括号里的放到最外层右边那个之后，引号没配对的放到句末标点之前。 */
    private int place(int lineStart, int end, int sentenceEnd) {
        Deque<Character> open = new ArrayDeque<>();
        for (int i = lineStart; i < end; i++) quote(open, i);
        int place = end;
        if (!open.isEmpty()) {
            boolean quoted = open.stream().anyMatch(c -> c != ')' && c != '）');
            boolean closed = false;
            int depth = open.size();
            for (int i = end; i < sentenceEnd && !open.isEmpty(); i++) {
                quote(open, i);
                if (open.size() < depth) {
                    depth = open.size();
                    place = i + 1;
                    closed = open.stream().allMatch(c -> c == ')' || c == '）');
                }
            }
            if (quoted && !closed) {
                place = sentenceEnd;
                while (place > end && "。！？.!?\n\r ".indexOf(text.charAt(place - 1)) >= 0) place--;
            }
        }
        // 「**12月24日（周三）**」：放到加粗外面
        int mark = place;
        while (mark < text.length() && mark < sentenceEnd && mark - place < 3 && "*_".indexOf(text.charAt(mark)) >= 0) mark++;
        if (mark > place) {
            String run = text.substring(place, mark);
            int count = 0;
            for (int i = text.indexOf(run, lineStart); i >= 0 && i < place; i = text.indexOf(run, i + run.length())) count++;
            if (count % 2 == 1) place = mark;
        }
        return place;
    }

    /** 栈里放的是等着的右边那个。 */
    private void quote(Deque<Character> open, int i) {
        char c = text.charAt(i);
        int opener = OPENERS.indexOf(c);
        if (opener >= 0) open.push(CLOSERS.charAt(opener));
        else if (c == '’' && latin(i - 1) && latin(i + 1)) return;
        else if (CLOSERS.indexOf(c) >= 0) {
            // 全角半角括号混配照收
            char want = c == ')' ? '）' : c;
            while (open.stream().anyMatch(o -> (o == ')' ? '）' : o) == want)) {
                char top = open.pop();
                if ((top == ')' ? '）' : top) == want) break;
            }
        } else if (c == '"') {
            if (open.contains('"')) while (open.pop() != '"') { }
            else if (i == 0 || !Character.isDigit(text.charAt(i - 1))) open.push('"');
        } else if (c == '\'') {
            if (open.contains('\'')) {
                if (!latin(i + 1)) while (open.pop() != '\'') { }
            } else if (!latin(i - 1) && i + 1 < text.length() && !Character.isWhitespace(text.charAt(i + 1))) open.push('\'');
        }
    }

    private boolean inTableRow(int at) {
        int i = lineStart(at);
        while (i < at && (text.charAt(i) == ' ' || text.charAt(i) == '\t' || text.charAt(i) == '>')) i++;
        return i < at && text.charAt(i) == '|';
    }

    /** 单元格最后一个字之后；字还没到齐返回 -1。 */
    private int cellEnd(int from, boolean atEnd) {
        int i = from;
        while (i < text.length() && i - from < SENTENCE && text.charAt(i) != '\n' && (text.charAt(i) != '|' || text.charAt(i - 1) == '\\')) i++;
        if (i >= text.length() && !atEnd) return -1;
        if (i - from >= SENTENCE) return from;
        while (i > from && Character.isWhitespace(text.charAt(i - 1))) i--;
        return i;
    }

    private int lineStart(int at) {
        return text.lastIndexOf("\n", at - 1) + 1;
    }

    private boolean latin(int at) {
        return at >= 0 && at < text.length() && text.charAt(at) < 0x250 && Character.isLetterOrDigit(text.charAt(at));
    }

    // ==================== 一句到哪里 ====================

    /** 从 {@code from} 起这一句的末尾（含紧跟的右引号）；字还没到齐返回 -1。协议标签也算句末。 */
    private int sentenceEnd(int from, boolean atEnd) {
        for (int i = from; ; i++) {
            if (i - from >= SENTENCE) return i;
            if (i >= text.length()) return atEnd ? i : -1;
            char c = text.charAt(i);
            if (c == '<') {
                if (i + 1 >= text.length()) return atEnd ? i : -1;
                if (tagStart(i)) return i;
            }
            int ends = endsSentence(i);
            if (ends < 0 && !atEnd) return -1;
            if (ends > 0) {
                int end = i + 1;
                if (c != '\n') while (end < text.length() && (CLOSERS.indexOf(text.charAt(end)) >= 0 || text.charAt(end) == '"')) end++;
                return end >= text.length() && c != '\n' && !atEnd ? -1 : end;
            }
        }
    }

    private int sentenceStart(int at) {
        int i = at;
        while (i > 0 && at - i < SENTENCE && endsSentence(i - 1) <= 0 && !tagEnd(i - 1)) i--;
        return i;
    }

    private int previousSentenceStart(int sentenceStart) {
        int i = sentenceStart;
        while (i > 0 && Character.isWhitespace(text.charAt(i - 1))) i--;
        if (i == 0 || tagEnd(i - 1)) return sentenceStart;
        return sentenceStart(i - 1);
    }

    /** 1 = 句末，0 = 不是，-1 = 要看后面的字才知道。 */
    private int endsSentence(int at) {
        char c = text.charAt(at);
        if ("。！？\n".indexOf(c) >= 0) return 1;
        if (".!?".indexOf(c) < 0) return 0;
        int next = at + 1;
        while (next < text.length() && text.charAt(next) == ' ') next++;
        if (next >= text.length()) return -1;
        if (next == at + 1) return 0;
        if (c != '.') return 1;
        int word = at;
        while (word > 0 && latin(word - 1) && !Character.isDigit(text.charAt(word - 1))) word--;
        boolean abbreviation = at - word >= 1 && at - word <= 3;
        return abbreviation || Character.isDigit(text.charAt(next)) || Character.isLowerCase(text.charAt(next)) ? 0 : 1;
    }

    private boolean tagStart(int at) {
        char next = text.charAt(at + 1);
        return next == '/' || next == '_' || next == '｜' || next == '|' || next >= 'A' && next <= 'Z' || next >= 'a' && next <= 'z';
    }

    private boolean tagEnd(int at) {
        if (text.charAt(at) != '>') return false;
        int open = text.lastIndexOf("<", at);
        return open >= 0 && tagStart(open) && text.lastIndexOf(">", at - 1) < open;
    }

    private static int weekday(LocalDate date) {
        return date.getDayOfWeek().getValue();
    }

    private static int weekdayOf(Matcher m) {
        return m.group("en") != null ? enWeekday(m.group("en")) : zhWeekday(m.group("zh"));
    }

    private static int zhWeekday(String day) {
        return Math.min("一二三四五六日天".indexOf(day), 6) + 1;
    }

    private static int enWeekday(String name) {
        return "montuewedthufrisatsun".indexOf(name.substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
    }

    private static int enMonth(String name) {
        return "janfebmaraprmayjunjulaugsepoctnovdec".indexOf(name.substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
    }

    /** 这种写法里没有这一组返回 null。 */
    private static String group(Matcher m, String name) {
        return m.pattern().pattern().contains("(?<" + name + ">") ? m.group(name) : null;
    }

    private static int num(Matcher m, String group) {
        return Integer.parseInt(m.group(group));
    }
}
