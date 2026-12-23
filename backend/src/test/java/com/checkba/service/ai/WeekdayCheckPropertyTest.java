// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 不变式（dev-board#2588）：对任意输入，删掉输出里的注必须逐字等于输入；每条注说的「年月日 + 星期」按日历必须为真；
 * 星期正确的输入一条注都没有；流式与整段一致。唯一允许的例外单列计数：近档（今天 -7 到 +60 天）里、
 * 别的年份只出现在工具结果或隔段前文中，对那一年成立的日期会得到假定式的注（注是真话，也写明了假定的年份）。这里的正则刻意另写一份，不用实现里的那份。
 */
class WeekdayCheckPropertyTest {

    private static final Pattern NOTE = Pattern.compile("（按日[历曆]，(\\d+年\\d+月\\d+日)是[周週](.)）|（若指(\\d+)年，[这這]一天是[周週](.)）"
            + "| \\(calendar: (\\w+), (\\w+ \\d+, \\d+)\\)| \\(if this means (\\d+), that day is a (\\w+)\\)");
    /** 另写一份的「日期 + 星期」，松：中间隔几个字、谁先谁后都行。 */
    private static final String ZH_DAY = "(?:周|週|星期|礼拜|禮拜|[（(])(?<zw>[一二三四五六日天])", EN_DAY = "(?<ew>Mon|Tue|Wed|Thu|Fri|Sat|Sun)[a-z]*",
            NUMBERS = "(?:(?<y>\\d{4}) ?[年./-] ?)?(?<m>\\d{1,2}) ?[月./-] ?(?<d>\\d{1,2})(?!\\d)", MONTH = "(?<mon>Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.? +(?<ed>\\d{1,2})(?!\\d)(?:[a-z]{2})?(?:, (?<ey>\\d{4}))?",
            DAY_MONTH = "(?<ed>\\d{1,2})(?:[a-z]{2})? (?<mon>Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?(?:,? (?<ey>\\d{4}))?", GAP = "[^\\n]{0,24}?";
    private static final List<Pattern> PAIRS = List.of(NUMBERS + GAP + ZH_DAY, ZH_DAY + GAP + NUMBERS, NUMBERS + GAP + EN_DAY, EN_DAY + GAP + NUMBERS, EN_DAY + GAP + MONTH, MONTH + GAP + EN_DAY, EN_DAY + GAP + DAY_MONTH, DAY_MONTH + GAP + EN_DAY)
            .stream().map(Pattern::compile).toList();
    private static final DateTimeFormatter ZH = DateTimeFormatter.ofPattern("yyyy年M月d日"), EN = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH);
    private static final List<LocalDate> TODAYS = todays();

    private long inputs, notes, nearNotes, farNotes, allowedAssumed, notEqual, falseNotes, rightPairNoted, streamDiffers;
    private final List<String> failures = new ArrayList<>();

    private static List<LocalDate> todays() {
        List<LocalDate> out = new ArrayList<>();
        for (int month = 1; month <= 12; month++) out.add(LocalDate.of(2026, month, Math.min(28, month * 5 - 2)));
        // 12 月下旬、1 月上旬：没写年份的日期跨年
        out.addAll(List.of(LocalDate.of(2026, 12, 23), LocalDate.of(2026, 12, 30), LocalDate.of(2027, 1, 5)));
        return out;
    }

    private static boolean near(LocalDate d, LocalDate today) {
        LocalDate nearest = WeekdayCheck.nearest(d.getMonthValue(), d.getDayOfMonth(), today);
        return !nearest.isBefore(today.minusDays(7)) && !nearest.isAfter(today.plusDays(60));
    }

    /** 星期对那一年是对的、那一年只在工具结果或隔段前文里：近档允许一条假定式的注，远档不许。@return 是不是错注 */
    private boolean wronglyNoted(int made, String text, LocalDate d, LocalDate today, WeekdayCheck.Sources sources) {
        if (made == 0) return false;
        String out = WeekdayCheck.annotate(text, today, sources);
        if (!near(d, today) || !out.contains("若指") && !out.contains("if this means")) return true;
        allowedAssumed++;
        return false;
    }

    private static char zh(LocalDate d) {
        return "一二三四五六日".charAt(d.getDayOfWeek().getValue() - 1);
    }

    private static String en(LocalDate d) {
        return d.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }

    /** 每天 × 每种写法轮流分给各个「今天」，每种组合都轮得到几次；全排列要跑十分钟。 */
    private static List<String> some(List<String> texts, LocalDate today, LocalDate d) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) if ((d.toEpochDay() + i + TODAYS.indexOf(today)) % 5 == 0) out.add(texts.get(i));
        return out;
    }

    /** @return 加了几条注 */
    private int verify(String text, LocalDate today, Random chunks) {
        return verify(text, today, WeekdayCheck.Sources.NONE, chunks);
    }

    private int verify(String text, LocalDate today, WeekdayCheck.Sources sources, Random chunks) {
        inputs++;
        String out = WeekdayCheck.annotate(text, today, sources);
        List<WeekdayCheck.Note> made = out.equals(text) ? List.of() : new ArrayList<>(WeekdayCheck.notes(ModelAuthoredResultFilter.strip(text), today, sources));
        notes += made.size();
        if (!NOTE.matcher(out).replaceAll("").equals(text)) {
            notEqual++;
            failures.add("改了字：" + today + " " + text + " → " + out);
        }
        for (WeekdayCheck.Note note : made) {
            if (near(note.date(), today)) nearNotes++;
            else farNotes++;
            if (!isTrue(note)) {
                falseNotes++;
                failures.add("注是假的：" + today + " " + out);
            }
            if (note.date().getYear() < 1900 || note.date().getYear() > 2100) {
                falseNotes++;
                failures.add("注里的年份不是公历年份：" + today + " " + out);
            }
            if (!somePairIsWrong(text, note.date())) {
                rightPairNoted++;
                failures.add("这一对是对的却有注：" + today + " " + out);
            }
        }
        if (chunks != null) {
            WeekdayCheck stream = new WeekdayCheck(today, sources);
            ModelAuthoredResultFilter filter = new ModelAuthoredResultFilter();
            InternalReminderFilter reminders = new InternalReminderFilter();
            StringBuilder streamed = new StringBuilder();
            for (int i = 0; i < text.length(); ) {
                int to = Math.min(text.length(), i + 1 + chunks.nextInt(9));
                streamed.append(stream.feed(reminders.feed(filter.feed(text.substring(i, to)))));
                i = to;
            }
            streamed.append(stream.feed(reminders.feed(filter.flush()) + reminders.flush())).append(stream.flush());
            // 落库那份的算法，见 AgentStreamHandler.annotated
            String saved = ModelAuthoredResultFilter.strip(WeekdayCheck.annotate(InternalReminderFilter.strip(text), today, sources));
            if (!streamed.toString().equals(saved)) {
                streamDiffers++;
                failures.add("流式不同：" + today + " " + saved + " ≠ " + streamed);
            }
        }
        return made.size();
    }

    private static boolean isTrue(WeekdayCheck.Note note) {
        Matcher m = NOTE.matcher(note.text());
        if (!m.matches()) return false;
        LocalDate d = note.date();
        if (m.group(1) != null) return LocalDate.parse(m.group(1), ZH).equals(d) && m.group(2).charAt(0) == zh(d);
        if (m.group(3) != null) return Integer.parseInt(m.group(3)) == d.getYear() && m.group(4).charAt(0) == zh(d);
        if (m.group(5) != null) return LocalDate.parse(m.group(6), EN).equals(d) && m.group(5).equals(en(d));
        return Integer.parseInt(m.group(7)) == d.getYear() && m.group(8).equals(en(d));
    }

    /** 原文里有没有哪一处写着这个月日、而星期确实不是这一天的：有注就必须有。写了年份的按它自己的年份算。 */
    private static boolean somePairIsWrong(String text, LocalDate noted) {
        for (Pattern pattern : PAIRS) {
            Matcher m = pattern.matcher(text);
            for (int from = 0; m.find(from); from = m.start() + 1) {
                boolean zhDay = pattern.pattern().contains("<zw>"), numbers = pattern.pattern().contains("<m>");
                int month = numbers ? Integer.parseInt(m.group("m")) : "JanFebMarAprMayJunJulAugSepOctNovDec".indexOf(m.group("mon")) / 3 + 1;
                int day = Integer.parseInt(m.group(numbers ? "d" : "ed"));
                if ((month != noted.getMonthValue() || day != noted.getDayOfMonth())) continue;
                String year = m.group(numbers ? "y" : "ey");
                if (year != null && Integer.parseInt(year) != noted.getYear()) continue;
                int written = zhDay ? Math.min("一二三四五六日天".indexOf(m.group("zw")), 6) + 1 : "MonTueWedThuFriSatSun".indexOf(m.group("ew")) / 3 + 1;
                if (written != noted.getDayOfWeek().getValue()) return true;
            }
        }
        return false;
    }

    private void report(String name) {
        System.out.println("[WeekdayCheck property] " + name + ": inputs=" + inputs + " notes=" + notes + " (near=" + nearNotes + " far=" + farNotes + ") allowed-assumed=" + allowedAssumed + " not-equal-after-removing-notes=" + notEqual
                + " false-notes=" + falseNotes + " right-pair-noted=" + rightPairNoted + " stream-differs=" + streamDiffers);
        assertEquals(List.of(), failures.subList(0, Math.min(5, failures.size())));
    }

    private static List<String> withYear(LocalDate d, LocalDate w) {
        int m = d.getMonthValue(), n = d.getDayOfMonth(), y = d.getYear();
        String mon = d.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
        return List.of(y + "年" + m + "月" + n + "日（周" + zh(w) + "）开庭。", y + "年" + m + "月" + n + "日 星期" + zh(w) + "，开庭。", d + "（周" + zh(w) + "）开庭。",
                d + "(" + zh(w) + ") 开庭。", d + " (" + en(w).substring(0, 3) + ") hearing.", "Hearing on " + en(w) + ", " + mon + " " + n + ", " + y + " at 9:30.",
                mon + " " + n + ", " + y + " (" + en(w) + ") hearing.", "周" + zh(w) + "（" + y + "年" + m + "月" + n + "日）开庭。");
    }

    private static List<String> withoutYear(LocalDate d, LocalDate w) {
        int m = d.getMonthValue(), n = d.getDayOfMonth();
        String mon = d.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH), md = String.format("%02d-%02d", m, n);
        return List.of(m + "月" + n + "日（周" + zh(w) + "）付款。", m + "月" + n + "日 星期" + zh(w) + "，付款。", "付款：" + m + "月" + n + "日（礼拜" + zh(w) + "上午9:30）",
                "开庭（" + m + "月" + n + "日，周" + zh(w) + "）。", md + "(" + zh(w) + ") 付款", md + "(" + en(w).substring(0, 3) + ") payment",
                "| " + m + "月" + n + "日 | 周" + zh(w) + " |", "Paid on " + en(w) + ", " + mon + " " + n + ".", "On " + en(w) + ", " + mon + " " + n + " they paid.", mon + " " + n + " (" + en(w) + ") payment.",
                m + "/" + n + "（周" + zh(w) + "）付款", en(w) + " " + m + "/" + n + " payment", n + " " + mon.substring(0, 3) + " (" + en(w).substring(0, 3) + ") payment", m + "月有一笔：" + n + "日（周" + zh(w) + "）付款。");
    }

    /** 有歧义、一律不认的写法：写星期几都零注。 */
    private static List<String> ambiguous(LocalDate d, LocalDate w) {
        int m = d.getMonthValue(), n = d.getDayOfMonth();
        List<String> out = new ArrayList<>(List.of("周" + zh(w) + "（" + n + "日）付款", n + "日（周" + zh(w) + "）付款", en(w) + " (" + n + "th) payment", "the " + n + "th (" + en(w) + ") payment",
                n + "/" + m + "（周" + zh(w) + "）付款", "截止" + m + "月" + n + "日，周" + zh(w) + "上午9:30付款"));
        if (n <= 12) out.addAll(List.of(m + "/" + n + "（周" + zh(w) + "）付款", en(w) + " " + m + "/" + n + " payment", m + "/" + n + " (" + en(w).substring(0, 3) + ") payment"));
        return out;
    }

    /** 2025–2028 每一天 × 各写法 × 各个「今天」：星期对的零注；写了年份、星期错的恰好一条。 */
    @Test
    void everyDayInEveryForm() {
        Random random = new Random(2588);
        long right = 0, rightButNoted = 0;
        for (LocalDate today : TODAYS) {
            for (LocalDate d = LocalDate.of(2025, 1, 1); d.getYear() < 2029; d = d.plusDays(1)) {
                List<String> texts = new ArrayList<>(some(withYear(d, d), today, d));
                for (String s : some(withoutYear(d, d), today, d)) {
                    // 年份就在标题、引出句里
                    texts.add("## " + d.getYear() + "年时间线\n\n" + s);
                    texts.add("Payments in " + d.getYear() + ":\n\n" + s);
                    // 隔了一段
                    for (String apart : List.of(d.getYear() + "年时间线\n\n中间一段。\n\n" + s, "Timeline for " + d.getYear() + "\n\nA paragraph.\n\n" + s)) {
                        right++;
                        if (wronglyNoted(verify(apart, today, null), apart, d, today, WeekdayCheck.Sources.NONE)) {
                            rightButNoted++;
                            failures.add("年份在隔段前文里，本来就对：" + today + " " + apart);
                        }
                    }
                    if (d.equals(WeekdayCheck.nearest(d.getMonthValue(), d.getDayOfMonth(), today))) texts.add(s);
                }
                for (String s : texts) {
                    right++;
                    if (verify(s, today, null) > 0) {
                        rightButNoted++;
                        failures.add("本来就对：" + today + " " + s);
                    }
                }
                LocalDate wrong = d.plusDays(1 + random.nextInt(6));
                for (String s : some(withYear(d, wrong), today, d)) if (verify(s, today, random) != 1) failures.add("该有一条注：" + today + " " + s);
                for (String s : some(withoutYear(d, wrong), today, d)) verify(s, today, random);
                for (String s : some(ambiguous(d, random.nextBoolean() ? d : wrong), today, d)) if (verify(s, today, random) != 0) failures.add("有歧义的写法有注：" + today + " " + s);
            }
        }
        System.out.println("[WeekdayCheck property] right weekday: inputs=" + right + " noted=" + rightButNoted);
        report("every day in every form");
    }

    /**
     * 2025–2028 每一天 × 各个「今天」：年份只在用户的话或工具结果里（各种写法），以及写在引号里、话是前一天说的（「明天」）。
     * 星期对的，一条注都没有；只有年份仅在工具结果里、日期又在近档的，允许假定式的注（单列）。
     */
    @Test
    void everyDayWithTheYearInASourceOrInAQuote() {
        Random random = new Random(3);
        long right = 0, rightButNoted = 0;
        for (LocalDate today : TODAYS) {
            for (LocalDate d = LocalDate.of(2025, 1, 1); d.getYear() < 2029; d = d.plusDays(1)) {
                int y = d.getYear(), m = d.getMonthValue(), n = d.getDayOfMonth(), from = y - today.getYear() + 2;
                String mon = d.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
                List<String> told = List.of("把" + y + "年的付款按日期列一下", y + "年" + m + "月我们付了哪几笔款？", "What did we pay in " + mon + " " + y + "?", "付款流水（" + y + "年度）", m + "/" + n + "/" + y,
                        String.format("%d%02d%02d", y, m, n), mon.toUpperCase(Locale.ROOT) + " " + n + ", " + y, "民国" + (y - 1911) + "年" + m + "月" + n + "日", "二〇二" + "五六七八".charAt(y - 2025) + "年",
                        List.of("前年的付款", "去年的付款", "今年的付款", "明年的付款", "后年的付款").get(from), "FY" + y % 100,
                        y + "元旦前后付了哪几笔", y + "个税", y + "万科项目", y + "家装合同", y + "人民法院", y + " Shareholders' Agreement", y + " shares transfer", "台账（" + y + "）三期3号楼", "No. " + y + " payments only",
                        String.format("%d-%s-%d", n, mon.substring(0, 3), y % 100), String.format("%02d %s %d", n, mon.substring(0, 3), y % 100), mon.substring(0, 3) + "-" + y % 100,
                        String.format("%02d.%02d.%d", n, m, y % 100), String.format("%02d-%02d-%d", m, n, y % 100), String.format("%d/%02d/%02d", y % 100, m, n), String.format("%d%02d%02d", y % 100, m, n),
                        "4Q" + y % 100, y % 100 + "年Q4", "'" + y % 100,
                        List.of("two years ago", "last fiscal year", "this year", "the following year", y + " payments").get(from), List.of("两年前的", "上个年度的", "本年的", "次年的", y + "年度的").get(from));
                String source = told.get(random.nextInt(told.size()));
                // 一半的来源里另带一个案号
                if (random.nextBoolean()) source = "（202" + random.nextInt(9) + "）京01民初1234号，" + source;
                boolean tool = random.nextInt(3) == 0;
                var sources = WeekdayCheck.Sources.of(List.of(tool ? dev.langchain4j.data.message.ToolExecutionResultMessage.from("1", "read_matter_file", source)
                        : dev.langchain4j.data.message.UserMessage.from(source)));
                List<String> texts = new ArrayList<>(some(withoutYear(d, d), today, d));
                LocalDate said = d.minusDays(1);
                String saidOn = said.getYear() + "年" + said.getMonthValue() + "月" + said.getDayOfMonth() + "日";
                List<String> quotes = List.of("对方" + saidOn + "的微信说：“明天（" + y + "年" + m + "月" + n + "日，周" + zh(d) + "）付款”。",
                        "对方" + y + "年的邮件写道：“明天（" + m + "月" + n + "日，周" + zh(d) + "）寄出证据”。",
                        "In " + y + " she wrote: \"tomorrow (" + en(d) + ", " + mon + " " + n + ", " + y + ") we close.\"", "大前天（" + y + "年" + m + "月" + n + "日，周" + zh(d) + "）",
                        "the day before yesterday (" + en(d) + ", " + mon + " " + n + ", " + y + ")");
                for (String s : texts) {
                    right++;
                    int made = verify(s, today, sources, random);
                    if (tool ? wronglyNoted(made, s, d, today, sources) : made > 0) {
                        rightButNoted++;
                        failures.add("年份在来源里，本来就对：" + today + " [" + source + "] " + s);
                    }
                }
                for (String s : some(quotes, today, d)) {
                    right++;
                    if (verify(s, today, random) > 0) {
                        rightButNoted++;
                        failures.add("引文里本来就对：" + today + " " + s);
                    }
                }
                LocalDate wrong = d.plusDays(1 + random.nextInt(6));
                for (String s : some(withoutYear(d, wrong), today, d)) verify(s, today, sources, random);
            }
        }
        System.out.println("[WeekdayCheck property] right weekday, year in a source / in a quote: inputs=" + right + " noted=" + rightButNoted);
        report("year in a source or in a quote");
    }

    /**
     * 来源与前文里只有案号、文号的年份：与没有来源时一字不差。真发生在那一年的日期会得到假定式的注，这是允许的，单列；
     * 注本身仍须为真、且只能是假定式。
     */
    @Test
    void everyDayWithOnlyACaseNumber() {
        Random random = new Random(4);
        long allowed = 0;
        for (LocalDate today : TODAYS) {
            for (LocalDate d = LocalDate.of(2025, 1, 1); d.getYear() < 2029; d = d.plusDays(1)) {
                int y = d.getYear();
                String number = List.of("（" + y + "）京01民初1234号", "法释〔" + y + "〕17号", "京仲裁字（" + y + "）第0012号", "Case No. " + y + "-CV-1234", "[" + y + "] EWHC 123", y + " WL 12345").get(random.nextInt(6));
                var sources = WeekdayCheck.Sources.of(List.of(dev.langchain4j.data.message.UserMessage.from(number + "什么时候开庭？")));
                for (String s : some(withoutYear(d, d), today, d)) {
                    int made = verify(s, today, sources, random);
                    allowed += made;
                    String out = WeekdayCheck.annotate(s, today, sources);
                    if (!out.equals(WeekdayCheckTest.annotate(s, today))) failures.add("案号的年份起了作用：" + today + " [" + number + "] " + out);
                    if (made > 0 && !out.contains("若指") && !out.contains("if this means")) failures.add("不是假定式：" + out);
                    if (made != verify("本案" + number + "。\n\n" + s, today, random)) failures.add("前文案号的年份起了作用：" + today + " " + number + " " + s);
                }
            }
        }
        System.out.println("[WeekdayCheck property] only a case number: allowed assumed notes=" + allowed);
        report("only a case number");
    }

    /**
     * 2025–2028 每一天 × 日期自己带着纪年。换算得出的（民国、令和、两位年份、中文数字）：对的零注，错的恰好一条、说的就是那一年；
     * 换算不出的（佛历、回历……）：写星期几都零注。
     */
    @Test
    void everyDayWithItsOwnEraYear() {
        Random random = new Random(5);
        long right = 0, rightButNoted = 0;
        for (LocalDate today : TODAYS) {
            for (LocalDate d = LocalDate.of(2025, 1, 1); d.getYear() < 2029; d = d.plusDays(1)) {
                int y = d.getYear();
                String md = d.getMonthValue() + "月" + d.getDayOfMonth() + "日";
                LocalDate wrong = d.plusDays(1 + random.nextInt(6));
                for (String era : List.of("民国" + (y - 1911) + "年", "令和" + (y - 2018) + "年", "R" + (y - 2018) + "年", y % 100 + "年", "二〇二" + "五六七八".charAt(y - 2025) + "年")) {
                    right++;
                    if (verify(era + md + "（周" + zh(d) + "）签约。", today, random) > 0) {
                        rightButNoted++;
                        failures.add("纪年本来就对：" + today + " " + era + md);
                    }
                    String text = era + md + "（周" + zh(wrong) + "）签约。";
                    if (verify(text, today, random) != 1 || !annotated(text, today).contains("（按日历，" + y + "年" + md + "是周" + zh(d) + "）")) failures.add("说的不是那一年：" + annotated(text, today));
                }
                for (String era : List.of("佛历" + (y + 543) + "年", "佛曆" + (y + 543) + " 年 ", (y + 543) + "年", "回历" + (y - 578) + "年", "皇纪" + (y + 660) + "年", "佛历" + y + "年")) {
                    if (verify(era + md + "（周" + zh(random.nextBoolean() ? d : wrong) + "）签约。", today, random) > 0) {
                        falseNotes++;
                        failures.add("换算不了的纪年有注：" + today + " " + era + md);
                    }
                }
            }
        }
        System.out.println("[WeekdayCheck property] right weekday, the date's own era year: inputs=" + right + " noted=" + rightButNoted);
        report("the date's own era year");
    }

    private static String annotated(String text, LocalDate today) {
        return WeekdayCheckTest.annotate(text, today);
    }

    /** 复审的全部输入 × 各个「今天」× 随机切块。 */
    @Test
    void reviewInputsInRandomChunks() {
        Random random = new Random(1);
        for (String[] input : WeekdayCheckTest.reviewInputs()) {
            WeekdayCheck.Sources sources = WeekdayCheckTest.sources(input);
            for (LocalDate today : TODAYS) verify(input[1], today, sources, random);
            for (int i = 0; i < 30; i++) verify(input[1], WeekdayCheckTest.TODAY, sources, random);
        }
        report("review inputs");
    }

    /** 日期、引号、标签、代码、表格、残缺标记随便拼。 */
    @Test
    void randomSoup() {
        String[] pieces = {"12月24日（周三）", "12月25日（周四）", "2026年12月24日（星期三）", "12月24日（明天，周三）", "12-24(三)", "周三，12月24日", "周三（12月24日）", "明天（12月24日，周三）",
                "Wednesday, December 24", "Dec 24 (Wed)", "December 25, 2026 (tomorrow, Thursday)", "12月24日", "周四", "12-", "12月", "（", "）", "(", ")", "「", "」", "“", "”", "\"", "'", "《", "》",
                "。", "，", "！", ". ", ", ", "? ", "\n", "\n\n", " ", "| ", " |", "|---|\n", "> ", "- ", "    ", "**", "_", "`", "```\n", "~~~", "2025年", "去年", "FY25", "次年", "（2025）京1号",
                "<final>", "</final>", "<thinking>", "</thinking>", "<tool_code>", "</tool_code>", "<tool_output>", "</tool_output>", "<artifact type=\"x\">", "</artifact>", "<question>", "</question>",
                "<b>", "</b>", "<", ">", "<br/>", "[", "](a.docx)", "https://a.cn/", ".docx", "开庭", "hearing ", "（若指", "（按日历，", " (calendar: ", "系统", "\r\n", "農曆", "农历", "😀", "{\"a\":\"", "\"}", "[系统提醒] 你还没有回复用户。", "系统复算：「68÷7」写作 9，应为 9.7", "每年", "R7年", "20251224", "编号：", "佛历2568年", "民国114年", "24-Dec-25", "2025元旦", "周四（25日）", "25日（周四）", "Thursday 12/25", "12/25 (Thu)", "1/8（周四）", "12月25日 (Thu)", "Thursday (25th)"};
        Random random = new Random(20261222);
        for (int i = 0; i < 60_000; i++) {
            StringBuilder text = new StringBuilder();
            for (int n = 2 + random.nextInt(14); n > 0; n--) text.append(pieces[random.nextInt(random.nextInt(3) == 0 ? 11 : pieces.length)]);
            verify(text.toString(), TODAYS.get(random.nextInt(8) == 0 ? random.nextInt(12) : 11).withDayOfMonth(23), random);
        }
        report("random soup");
    }
}
