// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一段文件正文里的日期清单，由代码按日历算好交给模型（dev-board#2588）。纯函数；清单另起一块接在原文后面，从不碰模型的回答。
 *
 * <p><b>宁可不说，不可说错。</b>这里的话署着「由系统算出」。三次独立审查先后证明：推年份会错，认日期的写法放宽一点也会错
 * （3号房、第 2 页共 3 页、2000 股、24 Dec 25、版本 2022.3.10、姓 Sun 的签字人）。所以是白名单：只认下面几种原样写法，
 * 前后的字也只认列出来的，其余一律不说——模型手里有原文，也有日期与星期对照表。
 * <ul>
 *   <li>写着四位年份的（{@link #EXPLICIT}）：星期、与今天的关系，都是日历上的事实；</li>
 *   <li>没写年份的，只在后面紧跟着括号里的星期、且今天起 {@link #NEAR_DAYS} 天内就有这一天时，说「如果是今年，就是……」，
 *       星期不同就请律师核对。</li>
 * </ul>
 * 要放宽写法，先拿 {@code date-facts/snippets.txt} 与真实文书跑一遍；不确定就不加。
 */
public final class DateFacts {

    static final int MAX_DATES = 40;
    /** 整块（含标题与说明）不超过这么长。 */
    public static final int MAX_CHARS = 3000;
    /** 没写年份的日期，只有这么多天内会到的才提。 */
    static final int NEAR_DAYS = 45;
    private static final int EXCERPT = 40;
    private static final int MAX_ASKED = 8;
    /** 只看这么长；整件事最多花这么久（正文是别人写的，不能让一份文件卡住对话）。 */
    static final int MAX_SCAN = 200_000;
    static volatile long budgetMillis = 200;
    /** 一行只往两边看这么远。 */
    private static final int LINE = 400;

    // ==================== 写法（白名单；所有空隙都有上限） ====================

    private static final String MONTH = "(?:January|February|March|April|May|June|July|August|September|October|November|December"
            + "|JANUARY|FEBRUARY|MARCH|APRIL|MAY|JUNE|JULY|AUGUST|SEPTEMBER|OCTOBER|NOVEMBER|DECEMBER|(?:Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sept?|Oct|Nov|Dec)\\.?)";
    private static final String HAN = "[〇○零一二三四五六七八九]";
    /** 写着四位年份的：2026年12月25日（部件之间最多一个空格，只认「日」）、二〇二六年十二月二十五日、2026-12-25、2026/12/25、December 25, 2026、25 December 2026。 */
    static final Pattern EXPLICIT = Pattern.compile("(?=[\\d〇○零一二三四五六七八九JFMASOND])(?:"
            + "(?<y>\\d{4}) ?年 ?(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?日"
            + "|(?<hy>" + HAN + "{4})年(?<hm>十[一二]?|[一二三四五六七八九])月(?<hd>三十一?|[二廿]?十[一二三四五六七八九]?|廿[一二三四五六七八九]|[一二三四五六七八九])日"
            + "|(?<iy>\\d{4})(?:-(?<im>\\d{2})-(?<id>\\d{2})|/(?<sm>\\d{1,2})/(?<sd>\\d{1,2}))"
            + "|(?<mon>" + MONTH + ") (?<ed>\\d{1,2})(?: ?(?:st|nd|rd|th))?,? (?<ey>\\d{4})"
            + "|(?<ed2>\\d{1,2}) (?<mon2>" + MONTH + ") (?<ey2>\\d{4}))");
    private static final String ZH_WEEKDAY = "(?:周|週|星期|礼拜|禮拜)[一二三四五六日天]";
    private static final String EN_FULL = "(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday)";
    /** 括号里只有星期。Sat、Sun 不认：考试名、报纸名、姓。 */
    private static final String IN_BRACKETS = " ?(?:（(?:" + ZH_WEEKDAY + "|" + EN_FULL + ")）|\\((?:" + ZH_WEEKDAY + "|" + EN_FULL + "|(?:Mon|Tues?|Wed|Thu|Thurs|Fri)\\.?)\\))";
    /** 没写年份的：12月25日、December 25。文件里还得紧跟着 {@link #IN_BRACKETS}。 */
    private static final Pattern YEARLESS = Pattern.compile("(?=[\\dJFMASOND])(?:(?<m>\\d{1,2}) ?月 ?(?<d>\\d{1,2}) ?日|(?<mon>" + MONTH + ") (?<ed>\\d{1,2})(?:st|nd|rd|th)?(?![A-Za-z]))");

    // ==================== 前后的字 ====================

    /** 前面紧挨着数字、字母、# . - /，或隔着空格是数字（「1 2月5日」「Page 3 December」「第 9 行」），或在已删除的修订文字里：都不认。 */
    private static final Pattern BAD_LEFT = Pattern.compile("(?:[\\dA-Za-z_#./\\-–—第〇○零一二三四五六七八九十廿]|⟦[删刪原]:[^⟦⟧]{0,40}|\\d(?:st|nd|rd|th)?[ \\t]{1,40})\\z");
    private static final Pattern BAD_RIGHT = Pattern.compile("\\A(?:[\\d\\-–_#%]|[ \\t]{1,40}\\d|\\.\\d)");
    private static final String CLOCK_TIME = "(?:[01]?\\d|2[0-4]) ?(?:[时時点點]|[:：∶] ?[0-5]\\d(?!\\d))";
    /** 后面跟着数字的，只认钟点（前面最多两个空格或制表符，中间最多一个空格）：24时、9 时 30 分、9点、9:30、9∶30。24小时、25时、10号楼、9:3、2000 股不是。 */
    private static final Pattern CLOCK = Pattern.compile("\\A[ \\t]{0,2}" + CLOCK_TIME);
    /** 不是公历，或写明是农历的。 */
    private static final Pattern OTHER_CALENDAR = Pattern.compile("[农農阴陰旧舊夏][历曆]|佛[历曆]|回[历曆]|藏[历曆]|黄[历曆]|皇[历曆纪紀]|民国|民國|公元前|西元前|令和|平成|昭和|大正|明治|(?i:lunar|hijri|hebrew|julian)");
    private static final Pattern OTHER_CALENDAR_AFTER = Pattern.compile("\\A[ ]?[（(]?(?:[农農阴陰旧舊夏][历曆])[）)]?(?:[^一二三四五六七八九十正冬腊臘闰閏]|\\z)");
    /** 钟点后面不远处（同一句、12 字内）写明是农历的：9时30分许（农历）、上午9时（农历）。后面接着写农历几月几日、哪一年的，前面那个是公历；农历新年是节日。 */
    private static final Pattern OTHER_CALENDAR_AFTER_CLOCK = Pattern.compile("\\A[ \\t]{0,2}(?:(?:[上下中]午|凌晨|早上|晚上) ?)?" + CLOCK_TIME
            + "[^。；;\\n]{0,12}?[农農阴陰旧舊夏][历曆](?! ?(?:[\\d一二三四五六七八九十正冬腊臘闰閏初廿甲乙丙丁戊己庚辛壬癸]|新年|春节|春節|除夕))");
    /** 英文日期（年份在最后）后面：行末（下一行不是小写字母接着写的）、标点，或「at 9:30」。跟着别的词时，那四位数可能是数量：March 1, 2000 Preferred Shares。 */
    private static final Pattern EN_RIGHT = Pattern.compile("\\A(?:[ \\t]{0,40}(?:\\r?\\n(?![ \\t]{0,8}[a-z])|\\z)|[.;:?!)\\]”\"](?!\\d)|,(?![ \\t]{0,40}\\d)| at \\d{1,2}(?::\\d{2}|(?::\\d{2})? ?[ap]\\.?m)|" + IN_BRACKETS + ")");
    /** 25 December 2026：只认这几个词后面的。 */
    private static final Pattern DAY_FIRST_LEFT = Pattern.compile("(?<![A-Za-z])(?i:on|dated|date ?:|by|before|until|after|since|due|from) \\z");
    /** 2026-12-25、2026/12/25 常是编号：只认行首，或紧跟在这些词后面的。 */
    private static final Pattern NUMERIC_LEFT = Pattern.compile("(?:(?:\\A|\\n)[ \\t]{0,4}|(?:日期|时间|時間|付款日|到期日|签订日|签收日|生效日|截至|截止|于|自)[ ]?[:：]?[ ]?|(?<![A-Za-z])(?i:dated?|on|by|from|until|before|after|since|due|issued)[ ]?:? )\\z");
    private static final Pattern NUMERIC_RIGHT = Pattern.compile("\\A(?:[ \\t]{0,40}(?:\\r?\\n|\\z)|[，。；、;)）]|[.,](?!\\d)|前|起|止|至|[ \\t]{1,40}[^\\d\\s\\-–—/#号號批版第])");
    /** 前后不远处有这些的，数字写法多半是编号。 */
    private static final Pattern IDENTIFIER = Pattern.compile("[号號码碼]|订单|訂單|批次|版本|型[号號]|标准|标识|[电電][话話]|传真|傳真|邮编|郵編|https?:|www\\."
            + "|#|(?<![A-Za-z])(?i:no|nos|number|invoice|ref|refs|reference|references|id|code|version|ver|serial|order|case|docket|file|sku|batch|lot|model|policy|account|acct|tel|fax|phone|matter|release|build|part)(?![A-Za-z])");

    /** 年年都有的、时长、年龄：不是某一天。 */
    private static final Pattern NOT_A_DAY_LEFT = Pattern.compile("(?:刑期|余刑|餘刑|拘役|徒刑|管制|羁押|羈押|折抵|年龄|年齡|月龄|月齡|日龄|日齡|为期|為期|历时|歷時|共计?|满|滿|延长|延長|宽限|寬限|剩余?|剩餘?|还有|還有|期限为?|期限為?|[年每逢])[为為是：: ]{0,2}\\z");
    private static final Pattern NOT_A_DAY_RIGHT = Pattern.compile("\\A(?:[龄齡]|[ ]?(?:内|內|以内|以內|的?期限|的?宽限))");
    private static final Pattern RECURRING = Pattern.compile("每年|每逢|年年|各年|历年|(?i:every|each|annual|yearly)");
    /** 像年份的数：四位数、'25、25年、二〇二五。 */
    private static final Pattern YEAR_LIKE = Pattern.compile("(?<!\\d)[12]\\d{3}(?!\\d)|['’‘]\\d{2}(?!\\d)|\\d年|" + HAN + "{2,4}年|[去今明本前同当當次翌上来來该該]年|上一年|年度");
    /** 说的是哪一年、只是没写数字：December 28 (Sunday) last year。只看同一句，不去推是哪一年。 */
    private static final Pattern RELATIVE_YEAR = Pattern.compile("(?<![A-Za-z])(?i:(?:last|this|next|previous|prior)[ \\t]{1,3}year|the[ \\t]{1,3}year[ \\t]{1,3}before)(?![A-Za-z])|[去今明本前同当當次翌上来來该該]年|上一年");
    private static final Pattern YEAR_NUMBER = Pattern.compile("(?<!\\d)(?:(?:19|20)\\d{2}|2100)(?!\\d)|" + HAN + "{4}年");
    /** 一句到这里为止。英文句点前面是三个字母以内的词（Mr.、No.、Dec.）不算：把两句当一句，只会少说。 */
    private static final Pattern SENTENCE_END = Pattern.compile("[。;；]|(?<![A-Za-z])[A-Za-z]{4,40}\\.(?=\\s|\\z)|[^A-Za-z\\s]\\.(?=\\s|\\z)");
    private static final Pattern ANY_WEEKDAY = Pattern.compile(ZH_WEEKDAY + "|(?<![A-Za-z])(?i:(?:mon|tues?|wed(?:nes)?|thu(?:rs?)?|fri|sat(?:ur)?|sun)(?:day)?s?)(?![A-Za-z])");
    private static final Pattern WEEKDAY_IN_BRACKETS = Pattern.compile("\\A" + IN_BRACKETS);
    /** Friday, December 25, 2026：完整的英文星期，前面是行首或介词（Joe Friday、Black Friday 不是）。 */
    private static final Pattern WEEKDAY_BEFORE = Pattern.compile("(?:(?:\\A|\\n)[ \\t]{0,8}|(?<![A-Za-z])(?i:on|by|until|before|after|from|than) )(" + EN_FULL + "), \\z");

    /** 一个写着年份的日期；weekday 0 = 旁边没有贴着它写的星期。 */
    record Found(int at, int end, LocalDate date, int weekday) {}

    /** 看得太久：这一次什么都不给。 */
    static final class OverBudget extends RuntimeException {
        OverBudget() {
            super("date facts over budget", null, false, false);
        }
    }

    /** 给正则看的文字：每读几千个字看一次钟，一次匹配里也停得下来。 */
    private record Timed(String text, long deadline, int[] reads) implements CharSequence {
        Timed(String text, long deadline) {
            this(text, deadline, new int[1]);
        }

        @Override public int length() {
            return text.length();
        }

        @Override public char charAt(int index) {
            if ((++reads[0] & 0xfff) == 0 && System.nanoTime() > deadline) throw new OverBudget();
            return text.charAt(index);
        }

        @Override public CharSequence subSequence(int start, int end) {
            return text.substring(start, end);
        }

        @Override public String toString() {
            return text;
        }
    }

    private DateFacts() {
    }

    private static long deadline() {
        return System.nanoTime() + budgetMillis * 1_000_000;
    }

    // ==================== 清单 ====================

    /**
     * @param partial 这段文字不是文件全文（被截断、分页）：清单写明只覆盖读到的部分
     * @return 以换行开头的一块，不超过 {@link #MAX_CHARS}；没有可说的日期时为空串
     * @throws OverBudget 超过 {@link #budgetMillis} 毫秒
     */
    public static String block(String text, LocalDate today, boolean partial, boolean english) {
        return block(text, today, partial, english, null);
    }

    /** @param page 正文在 text 里的位置、头尾是不是被分页切断；null = 没有切断 */
    static String block(String text, LocalDate today, boolean partial, boolean english, com.checkba.service.ai.tools.ToolFileGuard.Page page) {
        if (text == null || text.isBlank()) return "";
        long deadline = deadline();
        boolean cut = text.length() > MAX_SCAN;
        String plain = halfWidth(cut ? text.substring(0, MAX_SCAN) : text);
        java.util.function.Predicate<Found> whole = notAtACut(plain, page, cut);
        record Row(Found f, boolean yearless, boolean mismatch, int rank) {}
        List<Row> rows = new ArrayList<>();
        for (Found f : explicit(plain, deadline)) {
            if (!whole.test(f)) continue;
            boolean mismatch = f.weekday() != 0 && f.weekday() != f.date().getDayOfWeek().getValue();
            rows.add(new Row(f, false, mismatch, f.date().isBefore(today) ? mismatch ? 2 : 3
                    : mismatch || !f.date().isAfter(today.plusDays(14)) ? 0 : !f.date().isAfter(today.plusDays(NEAR_DAYS)) ? 1 : 3));
        }
        for (Found f : yearless(plain, today, true, deadline)) if (whole.test(f)) rows.add(new Row(f, true, f.weekday() != f.date().getDayOfWeek().getValue(), 0));
        if (rows.isEmpty()) return "";
        String head = english
                ? "\n\n— Computed by the system from the calendar, for your use; not part of the file —\nToday is " + DateContext.day(today, true) + "."
                        + (partial || cut ? " This covers only the part that was read; the rest of the file may contain more dates." : "") + "\n"
                : "\n\n—— 以下由系统按日历算出，供你使用；不是文件原文 ——\n今天是 " + DateContext.day(today, false) + "。"
                        + (partial || cut ? "只覆盖读到的部分，后面的内容里可能还有日期。" : "") + "\n";
        int room = MAX_CHARS - head.length() - 100;   // 100：末尾那句「另有 N 个没有列出」
        Map<Integer, String> kept = new java.util.TreeMap<>();   // 按在原文里的先后写出来
        Set<String> seen = new LinkedHashSet<>();
        int omitted = rows.size(), written = 0;
        for (Row r : rows.stream().sorted(Comparator.comparingInt(Row::rank).thenComparingInt(x -> x.f().at())).toList()) {
            if ((++written & 0xff) == 0 && System.nanoTime() > deadline) throw new OverBudget();
            String line = "- " + describe(r.f(), plain, r.yearless(), r.mismatch(), today, english) + (english ? "In the file: “" : "原文「") + excerpt(plain, r.f()) + (english ? "”" : "」") + "\n";
            if (!seen.contains(line)) {
                if (kept.size() == MAX_DATES || line.length() > room) break;
                seen.add(line);
                kept.put(r.f().at(), line);
                room -= line.length();
            }
            omitted--;
        }
        StringBuilder out = new StringBuilder(head);
        kept.values().forEach(out::append);
        if (omitted > 0) {
            out.append(english ? omitted + " more dates not listed (the ones coming up soon are listed first).\n"
                    : "另有 " + omitted + " 处日期没有列出（先列快要到的）。\n");
        }
        return out.toString();
    }

    /** 切口旁边至少这么多字里的日期不看。 */
    private static final int EDGE = 40;
    /** 认一个日期时往两边看的字数（{@link #explicit}、{@link #yearless}）；此外只看它所在的行与上下各一行。 */
    private static final int AROUND = 48;

    /**
     * 分页可能正好切在一个日期中间：「2025年‖7月16日」「2026/12/2‖5」「1‖2月25日」，这一页看不出来。头被切断的，第一行（至少 {@link #EDGE} 字）
     * 不看；尾被切断的，最后一行（至少 {@link #EDGE} 字）不看；整页只有一行就都不看。认日期时看得到的前后文碰到这两段的也不看——
     * 所以切断的一页说出来的每一句，读全文时也会原样说出来（{@code DateSourcesTest} 逐字切了一遍）。只认换行，制表符、竖线隔开的一行表格算一行。
     */
    private static java.util.function.Predicate<Found> notAtACut(String text, com.checkba.service.ai.tools.ToolFileGuard.Page page, boolean overLimit) {
        int start = page == null ? 0 : page.start(), end = page == null || overLimit ? text.length() : page.end();
        int from = -1, to = Integer.MAX_VALUE;
        if (page != null && page.cutStart()) {
            int newline = text.indexOf('\n', start);
            from = Math.max(start + EDGE, newline < 0 || newline >= end ? text.length() : newline + 1);
        }
        if (overLimit || page != null && page.cutEnd()) to = Math.min(end - EDGE, text.lastIndexOf('\n', end - 1));
        int skipTo = from, skipFrom = to;
        if (skipTo < 0 && skipFrom == Integer.MAX_VALUE) return f -> true;
        return f -> {
            if (f.at() < start) return true;   // 抬头里的文件名是完整的
            int line = lineStart(text, f.at()), below = lineEnd(text, f.end());
            int seenFrom = Math.min(f.at() - AROUND, line == 0 ? 0 : lineStart(text, line - 1)), seenTo = Math.max(f.end() + AROUND, below >= text.length() ? below : lineEnd(text, below + 1));
            return (skipTo < 0 || seenFrom >= skipTo) && (skipFrom == Integer.MAX_VALUE || seenTo <= skipFrom);
        };
    }

    /**
     * 用户这句话里写到的日期，接在 {@link DateContext#calendar} 后面；没有可说的为空串。与文件同一套规矩：不猜年份，没写年份的从不说「已过去」；
     * 只是不要求后面有括号里的星期，也不说「请律师确认」（问的人就是律师）。
     */
    public static String asked(String message, LocalDate today, boolean english) {
        if (message == null || message.isBlank()) return "";
        String plain = halfWidth(message.length() > MAX_SCAN ? message.substring(0, MAX_SCAN) : message);
        Map<Integer, String> out = new java.util.TreeMap<>();
        Set<String> seen = new LinkedHashSet<>();
        try {
            long deadline = deadline();
            var whole = notAtACut(plain, null, message.length() > MAX_SCAN);
            for (Found f : explicit(plain, deadline)) {
                if (!whole.test(f)) continue;
                String line = DateContext.day(f.date(), english) + (english ? ", " : "，") + DateContext.relation(f.date(), today, english);
                if (seen.add(line)) out.put(f.at(), line);
            }
            for (Found f : yearless(plain, today, false, deadline)) {
                if (!whole.test(f)) continue;
                String line = plain.substring(f.at(), f.end()) + (english
                        ? " (no year given; " + ifYear(f.date(), today, true) + "; the year is taken as the next time this date comes up, say so if you mean another)"
                        : "（没写年份；" + ifYear(f.date(), today, false) + "；年份按最近的将来一次算，如不是请说明）");
                if (seen.add(line)) out.put(f.at(), line);
            }
        } catch (OverBudget e) {
            return "";
        }
        if (out.isEmpty()) return "";
        return (english ? "\n  - Dates the user asked about: " : "\n  - 用户问到的日期：")
                + String.join(english ? "; " : "；", out.values().stream().limit(MAX_ASKED).toList()) + (english ? "." : "。");
    }

    private static String describe(Found f, String text, boolean yearless, boolean mismatch, LocalDate today, boolean english) {
        LocalDate date = f.date();
        String real = weekdayName(date.getDayOfWeek().getValue(), english), said = f.weekday() == 0 ? "" : weekdayName(f.weekday(), english);
        if (!yearless) {
            return date + " " + real + (english ? " (" + DateContext.relation(date, today, true) + "). " : "（" + DateContext.relation(date, today, false) + "）。")
                    + (!mismatch ? "" : english ? "The file says " + said + "; the calendar says " + real + ". " : "文件写的是" + said + "，日历是" + real + "。");
        }
        String written = clean(text.substring(f.at(), f.end()));
        // 星期对不上：47 题里模型把「请确认年份」转述成「可能是往年的通知」，还拿案号的年份当依据。所以先说按哪一天准备，再说为什么要核实
        if (mismatch) {
            return english
                    ? written + ": no year is written. The nearest " + written + " is " + date + " (" + real + ", " + near(date, today, true) + "); prepare for that day first. The file prints " + said
                            + ", which may be a misprinted weekday or a notice from another year; have the lawyer check with the court right away. The year in a case number is the year the case was filed, not the year of the hearing. "
                    : written + "：没有写年份。最近的一个 " + written + " 是 " + date + "（" + real + "，" + near(date, today, false) + "），先按这一天准备。文件印的是" + said
                            + "，可能是星期印错，也可能不是今年的通知，请马上让律师向法院核实。案号里的年份是立案年份，不是开庭年份。";
        }
        return english
                ? written + " (this date has no year written): " + ifYear(date, today, true) + ". Ask the lawyer to confirm the year; do not decide it yourself. "
                : written + "（这个日期没写年份）：" + ifYear(date, today, false) + "。年份请向律师确认，不要自行判断是哪一年。";
    }

    /** 只说一个词，不说「后天，本周」。 */
    private static String near(LocalDate date, LocalDate today, boolean english) {
        String relation = DateContext.relation(date, today, english), comma = english ? ", " : "，";
        return !relation.startsWith("更晚") && relation.contains(comma) ? relation.substring(0, relation.lastIndexOf(comma)) : relation;
    }

    /** 如果是今年，就是 2026-12-25 星期五，后天。 */
    private static String ifYear(LocalDate date, LocalDate today, boolean english) {
        String relation = near(date, today, english);
        boolean thisYear = date.getYear() == today.getYear();
        String day = date + " " + weekdayName(date.getDayOfWeek().getValue(), english);
        return english ? "if it is " + (thisYear ? "this year" : date.getYear()) + ", it is " + day + ", " + relation
                : "如果是" + (thisYear ? "今年" : " " + date.getYear() + " 年") + "，就是 " + day + "，" + relation;
    }

    private static String weekdayName(int day, boolean english) {
        return english ? java.time.DayOfWeek.of(day).getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)
                : "星期" + "一二三四五六日".charAt(day - 1);
    }

    /** 日期所在的那一行，含日期本身，不超过 40 字；两头截掉过的用「…」标出（金额可能正好截在中间）。 */
    private static String excerpt(String text, Found f) {
        int start = Math.max(0, f.at() - 12), from = start + text.substring(start, f.at()).lastIndexOf('\n') + 1;   // 只看这 12 字：长长的一行里往回找到头，几千个日期就超时
        int limit = Math.min(text.length(), from + EXCERPT), end = text.substring(f.end(), Math.max(f.end(), limit)).indexOf('\n');
        int to = end < 0 ? Math.max(limit, f.end()) : f.end() + end;
        boolean cutBefore = from > 0 && text.charAt(from - 1) != '\n', cutAfter = to < text.length() && text.charAt(to) != '\n' && text.charAt(to) != '\r';
        if (from > 0 && Character.isLowSurrogate(text.charAt(from))) from++;
        if (to > from && Character.isHighSurrogate(text.charAt(to - 1))) to--;
        return (cutBefore ? "…" : "") + clean(text.substring(from, to)) + (cutAfter ? "…" : "");
    }

    private static final Pattern NOT_PRINTED = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\p{Cf}]"), SPACES = Pattern.compile(" {2,}");

    /** 引进清单的字：控制字符、换行与各种分行符换成空格，引号换一种，冒充系统说明的字样改掉。 */
    private static String clean(String quoted) {
        return SPACES.matcher(NOT_PRINTED.matcher(unsigned(quoted)).replaceAll(" ")).replaceAll(" ")
                .replace('「', '『').replace('」', '』').replace('“', '‘').replace('”', '’').strip();
    }

    private static final Pattern NOT_LETTERS = Pattern.compile("[^\\p{L}]+");
    private static final Pattern SYSTEM_WORD = Pattern.compile("(?i)系[^\\p{L}\\n]{0,4}[统統]|s[^\\p{L}\\n]{0,4}y[^\\p{L}\\n]{0,4}s[^\\p{L}\\n]{0,4}t[^\\p{L}\\n]{0,4}e[^\\p{L}\\n]{0,4}m");

    /**
     * 文件自己写着像系统说明的一行（「由系统按日历算出」「Computed by the System…」，夹着零宽字符、换了大小写也算）：标明是文件里的字，
     * 并把「系统」换掉，免得冒充。其余的行一个字不动。
     */
    static String unsigned(String text) {
        if (!SYSTEM_WORD.matcher(text).find()) return text;
        StringBuilder out = new StringBuilder(text.length() + 64);
        for (String line : text.split("(?<=\\n)", -1)) {
            String letters = NOT_LETTERS.matcher(java.text.Normalizer.normalize(line, java.text.Normalizer.Form.NFKC)).replaceAll("").toLowerCase(Locale.ROOT).replace('統', '统').replace('曆', '历');
            boolean imitates = letters.contains("系统按日历") || letters.contains("系统说明只给你看") || letters.contains("系统提醒") || letters.contains("不是文件原文")
                    || letters.contains("computedbythesystem") || letters.contains("systemfromthecalendar") || letters.contains("notefromthesystem") || letters.contains("systemreminder");
            boolean chinese = letters.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
            out.append(!imitates ? line : chinese ? "〔文件里的字；原文的「系统」换成了「本文件」〕" + SYSTEM_WORD.matcher(line).replaceAll("本文件")
                    : "[text of the file; its word for the system is replaced] " + SYSTEM_WORD.matcher(line).replaceAll("document"));
        }
        return out.toString();
    }

    // ==================== 认日期 ====================

    private static List<Found> explicit(String text, long deadline) {
        List<Found> out = new ArrayList<>();
        for (Matcher m = EXPLICIT.matcher(new Timed(text, deadline)); m.find(); ) {
            boolean dayFirst = m.group("mon2") != null, english = dayFirst || m.group("mon") != null, numeric = m.group("iy") != null;
            LocalDate date = m.group("y") != null ? date(m.group("y"), m.group("m"), m.group("d"))
                    : m.group("hy") != null ? date(String.valueOf(hanYear(m.group("hy"))), String.valueOf(han(m.group("hm"))), String.valueOf(han(m.group("hd"))))
                    : numeric ? date(m.group("iy"), m.group("im") != null ? m.group("im") : m.group("sm"), m.group("id") != null ? m.group("id") : m.group("sd"))
                    : dayFirst ? date(m.group("ey2"), String.valueOf(month(m.group("mon2"))), m.group("ed2"))
                    : date(m.group("ey"), String.valueOf(month(m.group("mon"))), m.group("ed"));
            if (date == null || date.getYear() < 1900 || date.getYear() > 2100) continue;
            String left = text.substring(Math.max(0, m.start() - AROUND), m.start()), right = text.substring(m.end(), Math.min(text.length(), m.end() + AROUND));
            if (BAD_LEFT.matcher(left).find() || BAD_RIGHT.matcher(right).find() && !CLOCK.matcher(right).find()) continue;
            if (OTHER_CALENDAR.matcher(left.substring(Math.max(0, left.length() - 16))).find() || OTHER_CALENDAR_AFTER.matcher(right).find()
                    || OTHER_CALENDAR_AFTER_CLOCK.matcher(right).find()) continue;
            // 整百整五十的「年份」更像数量：On March 1, 2000 …
            if (english && (!EN_RIGHT.matcher(right).find() || date.getYear() % 50 == 0)) continue;
            if (dayFirst && !DAY_FIRST_LEFT.matcher(left).find()) continue;
            if (numeric && (!NUMERIC_LEFT.matcher(left).find() || !NUMERIC_RIGHT.matcher(right).find()
                    || IDENTIFIER.matcher(left).find() || IDENTIFIER.matcher(right.substring(0, Math.min(8, right.length()))).find())) continue;
            out.add(new Found(m.start(), m.end(), date, weekdayOf(text, m.start(), m.end(), right, m.group("mon") != null)));
        }
        return out;
    }

    /** 没写年份、从今天起 {@link #NEAR_DAYS} 天内会到的。bracket：后面必须紧跟着括号里的星期。 */
    private static List<Found> yearless(String text, LocalDate today, boolean bracket, long deadline) {
        List<Found> out = new ArrayList<>();
        for (Matcher m = YEARLESS.matcher(new Timed(text, deadline)); m.find(); ) {
            int month = m.group("m") != null ? Integer.parseInt(m.group("m")) : month(m.group("mon")), day = Integer.parseInt(m.group("m") != null ? m.group("d") : m.group("ed"));
            LocalDate date = next(month, day, today);
            if (date == null || date.isAfter(today.plusDays(NEAR_DAYS))) continue;
            String left = text.substring(Math.max(0, m.start() - AROUND), m.start()), right = text.substring(m.end(), Math.min(text.length(), m.end() + AROUND));
            Matcher w = WEEKDAY_IN_BRACKETS.matcher(right);
            boolean weekday = w.find();
            if (bracket && !weekday) continue;
            if (weekday) right = right.substring(w.end());
            if (BAD_LEFT.matcher(left).find() || NOT_A_DAY_LEFT.matcher(left).find() || NOT_A_DAY_RIGHT.matcher(right).find()) continue;
            // 后面跟着数字的，只认钟点
            if (right.matches("(?s)[ \\t]{0,40}\\d.*") && !right.matches("(?s)[ \\t]{0,2}\\d{1,2}(?:[:：]\\d{2}|[时時点點]).*") || right.matches("(?s)[ ]?(?:[\\-–—_#%/]|\\.\\d).*")) continue;
            if (m.group("mon") != null && !weekday && !right.matches("(?s)[ \\t]{0,4}(?:\\z|\\r?\\n|[.,;:?!)\\]”\"]).*")) continue;
            // 同一行（以及折到上一行末尾、下一行开头的）写着像年份的数：写了年份，只是这里认不了
            int from = lineStart(text, m.start()), to = lineEnd(text, m.end());
            String line = text.substring(from, m.start()) + " ~ " + text.substring(m.end(), to);
            String above = text.substring(Math.max(0, from - 12), from).stripTrailing(), below = text.substring(to, Math.min(text.length(), to + 12)).stripLeading();
            if (yearInSentence(text, m.start(), m.end(), from, to) || YEAR_LIKE.matcher(line).find() || OTHER_CALENDAR.matcher(line).find() || RECURRING.matcher(line).find()
                    || text.substring(from, m.start()).isBlank() && above.matches("(?s).*[\\d年]")
                    || right.matches("[ \\t,，。.;；]{0,8}(?:(?s:\\r?\\n.*))?") && below.matches("(?s)[,，(（]?['’]?\\d{2,4}(?!\\d).*")) continue;
            out.add(new Found(m.start(), m.end(), date, weekday ? weekday(w.group()) : 0));
        }
        return out;
    }

    /**
     * 同一句里说了是哪一年：这一行里的 last year / this year；这一句是从上一行折下来的（上一行没有以句号、分号、冒号收住，也不是空行），
     * 上一行里属于这一句的部分写着年份、去年、last year 的也算（「定于2025年12月24日上午9时至⏎12月25日（星期四）」）。
     */
    private static boolean yearInSentence(String text, int start, int end, int from, int to) {
        String above = from == 0 ? "" : text.substring(lineStart(text, from - 1), from - 1).strip();
        boolean here = RELATIVE_YEAR.matcher(text.substring(from, to)).find(), there = YEAR_NUMBER.matcher(above).find() || RELATIVE_YEAR.matcher(above).find();
        if (!here && !there) return false;   // 绝大多数到此为止，下面再分句
        String before = lastSentence(text.substring(from, start)), after = text.substring(end, to);
        Matcher stop = SENTENCE_END.matcher(after);
        if (RELATIVE_YEAR.matcher(before + " ~ " + (stop.find() ? after.substring(0, stop.end()) : after)).find()) return true;
        if (!there || before.length() < start - from || above.matches("(?s).*[:：]")) return false;
        String wrapped = lastSentence(above);
        return YEAR_NUMBER.matcher(wrapped).find() || RELATIVE_YEAR.matcher(wrapped).find();
    }

    private static String lastSentence(String text) {
        int at = 0;
        for (Matcher m = SENTENCE_END.matcher(text); m.find(); ) at = m.end();
        return text.substring(at);
    }

    /** 贴着这个日期写的星期：后面括号里的，或「Friday, December 25, 2026」；而且这一行（连同上下各一行）只有这一个星期。否则为 0。 */
    private static int weekdayOf(String text, int start, int end, String right, boolean monthFirst) {
        int from = lineStart(text, start), to = lineEnd(text, end);
        Matcher after = WEEKDAY_IN_BRACKETS.matcher(right), before = WEEKDAY_BEFORE.matcher(text.substring(Math.max(0, start - 32), start));
        String said = after.find() ? after.group() : monthFirst && before.find() ? before.group(1) : null;
        if (said == null) return 0;
        String around = text.substring(from == 0 ? 0 : lineStart(text, from - 1), to >= text.length() ? text.length() : lineEnd(text, Math.min(text.length(), to + 1)));
        int count = 0;
        for (Matcher m = ANY_WEEKDAY.matcher(around); m.find(); ) count++;
        return count == 1 ? weekday(said) : 0;
    }

    private static int lineStart(String text, int at) {
        int floor = Math.max(0, at - LINE), newline = text.substring(floor, at).lastIndexOf('\n');
        return newline < 0 ? floor : floor + newline + 1;
    }

    private static int lineEnd(String text, int at) {
        int newline = text.substring(at, Math.min(text.length(), at + LINE)).indexOf('\n');
        return newline < 0 ? Math.min(text.length(), at + LINE) : at + newline;
    }

    private static int weekday(String said) {
        for (int i = 0; i < said.length(); i++) {
            int zh = "一二三四五六日天".indexOf(said.charAt(i));
            if (zh >= 0) return Math.min(zh + 1, 7);
            if (Character.isLetter(said.charAt(i)) && said.charAt(i) < 128) {
                return "montuewedthufrisatsun".indexOf(said.substring(i, i + 3).toLowerCase(Locale.ROOT)) / 3 + 1;
            }
        }
        return 0;
    }

    // ==================== 小工具 ====================

    /** 从今天（含）起第一次到这个月日；没有这一天为 null。 */
    private static LocalDate next(int month, int day, LocalDate today) {
        for (int y = today.getYear(); y <= today.getYear() + 8; y++) {
            LocalDate d = date(String.valueOf(y), String.valueOf(month), String.valueOf(day));
            if (d != null && !d.isBefore(today)) return d;
        }
        return null;
    }

    private static LocalDate date(String year, String month, String day) {
        try {
            return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** 全角数字、全角与不换行空格换成半角，一字换一字，位置不变。 */
    private static String halfWidth(String text) {
        StringBuilder sb = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\u3000' && c != '\u00a0' && (c < '０' || c > '９')) continue;
            if (sb == null) sb = new StringBuilder(text);
            sb.setCharAt(i, c == '\u3000' || c == '\u00a0' ? ' ' : (char) (c - '０' + '0'));
        }
        return sb == null ? text : sb.toString();
    }

    private static int hanYear(String s) {
        int n = 0;
        for (char c : s.toCharArray()) n = n * 10 + Math.max(0, "零一二三四五六七八九".indexOf(c));
        return n;
    }

    /** 五、十二、二十五、廿五、三十一。 */
    private static int han(String s) {
        s = s.replace("廿十", "二十").replace("廿", "二十");
        int ten = s.indexOf('十');
        if (ten < 0) return "零一二三四五六七八九".indexOf(s);
        return (ten == 0 ? 1 : "零一二三四五六七八九".indexOf(s.charAt(0))) * 10 + (s.length() == ten + 1 ? 0 : "零一二三四五六七八九".indexOf(s.charAt(ten + 1)));
    }

    private static int month(String s) {
        return "janfebmaraprmayjunjulaugsepoctnovdec".indexOf(s.substring(0, 3).toLowerCase(Locale.ROOT)) / 3 + 1;
    }
}
