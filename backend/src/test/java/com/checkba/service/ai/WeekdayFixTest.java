// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日期后面括号里的星期（dev-board#2662）：年份有依据就改对，没依据就去掉括号，其余一个字不动；逐字流与整段结果相同。 */
class WeekdayFixTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 25);   // 周五
    private static final String SUMMONS = "应到时间：2026年12月29日上午9时30分\n本案举证期限至2026年12月28日24时止";

    /** 整段的结果；顺便核对逐字、随机切开喂进去与它相同，再过一遍不再变。 */
    private static String fix(LocalDate today, String materials, String text) {
        String whole = WeekdayFix.fix(text, WeekdayFix.Sources.ofTexts(today, materials));
        Random random = new Random(text.hashCode());
        for (int round = 0; round < 4; round++) {
            WeekdayFix stream = new WeekdayFix(WeekdayFix.Sources.ofTexts(today, materials));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); ) {
                int to = round == 0 ? i + 1 : Math.min(text.length(), i + 1 + random.nextInt(9));
                out.append(stream.feed(text.substring(i, to)));
                assertTrue(text.substring(0, to).length() - out.length() <= WeekdayFix.HOLD + 8 * count(text), "holds one bracket at most");
                i = to;
            }
            assertEquals(whole, out + stream.flush(), text);
        }
        assertEquals(whole, WeekdayFix.fix(whole, WeekdayFix.Sources.ofTexts(today, materials)), "twice: " + text);
        return whole;
    }

    private static int count(String text) {
        return text.split("[（(]", -1).length;
    }

    private static void same(String materials, String... texts) {
        for (String text : texts) assertEquals(text, fix(TODAY, materials, text));
    }

    @Test
    @DisplayName("手机那句：材料里有 2026年12月28日 → 周一；没有材料 → 去掉括号、留日期")
    void thePhoneSentence() {
        String said = "举证期限截止 12 月 28 日（本周日）24 时。";
        assertEquals("举证期限截止 12 月 28 日（周一）24 时。", fix(TODAY, SUMMONS, said));
        assertEquals("举证期限截止 12 月 28 日24 时。", fix(TODAY, "", said));
        same(SUMMONS, "举证期限至**2026年12月28日（下周一）24时**", "12 月 28 日（周一）");
    }

    @Test
    @DisplayName("写了年份：中、繁、英各种写法都改对，沿用原来的字样与括号")
    void withAYear() {
        String[][] cases = {
                {"2027年1月5日（下周一）前支付", "2027年1月5日（周二）前支付"},
                {"2027 年 1 月 5 日（周一）", "2027 年 1 月 5 日（周二）"},
                {"2027-01-05（下下周周一）", "2027-01-05（周二）"},
                {"2027/1/5(星期天)", "2027/1/5(星期二)"},
                {"2027年1月5日（下個禮拜一）", "2027年1月5日（禮拜二）"},
                {"2027年1月5日（週一）前", "2027年1月5日（週二）前"},
                {"**2027年1月5日**（礼拜日），", "**2027年1月5日**（礼拜二），"},
                {"2027年1月5日 （这周日）", "2027年1月5日 （周二）"},
                {"January 5, 2027 (Monday)", "January 5, 2027 (Tuesday)"},
                {"due Jan 5, 2027 (Mon).", "due Jan 5, 2027 (Tue)."},
                {"5 January 2027 (next Monday)", "5 January 2027 (Tuesday)"},
                {"5 Jan 2027 (Mon.) at 9:30", "5 Jan 2027 (Tue) at 9:30"},
                {"2028年2月29日（周一）", "2028年2月29日（周二）"},
                {"2027年1月1日（周四）与 2026年12月31日（周五）", "2027年1月1日（周五）与 2026年12月31日（周四）"},
        };
        for (String[] c : cases) assertEquals(c[1], fix(TODAY, "", c[0]));
    }

    @Test
    @DisplayName("没写年份：材料写着这一天的完整日期 → 改对；没有、又在 45 天内 → 去掉；更远的不动")
    void withoutAYear() {
        assertEquals("1月5日（周二）前付款", fix(TODAY, "于2027年1月5日前支付", "1月5日（周三）前付款"));
        assertEquals("Jan 5 (Tue)", fix(TODAY, "pay by January 5, 2027", "Jan 5 (Mon)"));
        assertEquals("1月5日前付款", fix(TODAY, "每月5日前支付", "1月5日（周三）前付款"));
        assertEquals("| **1月5日** | 租金", fix(TODAY, "", "| **1月5日（下下周一）** | 租金"));
        assertEquals("December 28 at 9", fix(TODAY, "", "December 28 (Sunday) at 9"));
        assertEquals("截止 12 月 28 日，请留意", fix(TODAY, "", "截止 12 月 28 日 （周日），请留意"));
        assertEquals("2月8日开庭", fix(TODAY, "", "2月8日（周二）开庭"));                       // 第 45 天
        same("", "2月9日（周三）开庭", "11月9日（周五）", "2月29日（周一）", "13月5日（周一）");   // 第 46 天、过去 46 天、没有这一天
        // 另一年的同月同日也在材料里：说不准是哪一年，只去掉
        assertEquals("12月24日付款", fix(LocalDate.of(2026, 12, 23), "2025年12月24日付款\n期限2026年12月24日", "12月24日（周三）付款"));
        // 我们自己附的日期清单、文件的更新日期不是依据
        assertEquals("1月5日", fix(TODAY, "正文\n\n—— 以下由系统按日历算出，供你使用；不是文件原文 ——\n- 2027-01-05 星期二", "1月5日（周三）"));
        assertEquals("12月24日", fix(TODAY, "- fileId=1，传票.docx，更新于 2026-12-24", "12月24日（周三）"));
    }

    @Test
    @DisplayName("错的可能是日期：这一天材料里没有，差一两天的那一天有、又正好是这个星期 → 什么都不改")
    void theDateMayBeTheWrongOne() {
        String notice = "本案举证期限至2026年12月27日24时止";
        same(notice, "举证期限 12 月 26 日（周日）24 时", "举证期限 2026年12月26日（周日）", "2026年12月25日（本周日）", "12月28日（周日）", "December 26 (Sunday)");
        same("举证期限12月27日", "12 月 26 日（周日）");                                        // 材料没写年份也算
        assertEquals("举证期限截止 12 月 28 日（周一）", fix(TODAY, notice + "\n2026年12月28日核对", "举证期限截止 12 月 28 日（本周日）"));
        assertEquals("12 月 30 日", fix(TODAY, notice, "12 月 30 日（周日）"));                  // 差三天：照原规则
        assertEquals("2026年12月30日（周三）", fix(TODAY, notice, "2026年12月30日（周日）"));
        assertEquals("12 月 26 日", fix(TODAY, notice, "12 月 26 日（周五）"));                  // 差一天，但那天不是周五
    }

    @Test
    @DisplayName("一个字都不动：对的；括号里还有别的话；没有括号；表格；引文；文件原样这么印；别的年份与历法；代码、工具调用、思考")
    void leftAlone() {
        same("", "2026年12月28日（周一）", "2027年1月5日（周一，下周二之后的周一）", "2027年1月5日（下周一后的周二）", "2027年1月5日（周一、周二）", "2027年1月5日（明天，周一）",
                "12月28日周日", "12月28日是周日", "| 12月28日 | 周日 |", "Sunday, December 28", "2026年12月28日（Sun Yat-sen）", "12月（周日）", "第12月28日（周日）");
        same("", "通知写的是12月28日（周日）", "the notice says December 28 (Sunday)", "「12月28日（周日）」", "“2026年12月28日（周日）”", "《2026年12月28日（周日）会议》");
        same("开庭时间：12月27日（星期六）", "- 开庭时间：12月27日（星期六）", "2026年12月27日（星期六）");
        assertEquals("12月27日", fix(TODAY, "开庭时间：12月27日（星期六）", "12月27日（周六）"));    // 换了写法，不是照抄；年份说不准，只去掉
        same("", "2025年付款：12月24日（周三）", "去年 12月24日（周三）", "last year, December 24 (Wednesday)", "农历12月28日（周日）", "佛历2568年12月24日（周三）",
                "2025或2026年12月24日（周三）", "民国114年 12月24日（周三）", "1月5日或1月6日（周一）");
        same("", "`2026年12月28日（周日）`", "```\n2026年12月28日（周日）\n```", "<thinking>2026年12月28日（周日）</thinking>", "<artifact type=\"plan\">\n12月28日（周日）</artifact>",
                "<tool_code>task_create({\"title\":\"12月28日（周日）\"})</tool_code>12月28日（周日）", "<revisions-0123abcd-0123456789ab>2026年12月28日（周日）</revisions-0123abcd-0123456789ab>");
        assertEquals("```\nx\n```\n12月28日", fix(TODAY, "", "```\nx\n```\n12月28日（周日）"));
        assertEquals("<thinking>x</thinking><final>12月28日</final>", fix(TODAY, "", "<thinking>x</thinking><final>12月28日（周日）</final>"));
    }

    @Test
    @DisplayName("括号一直不闭合、在半路结束、换行、嵌套：原样放出，不卡住")
    void aBracketThatNeverCloses() {
        same("", "2026年12月28日（", "2026年12月28日（周", "2026年12月28日（周日", "2026年12月28日 ", "2026年12月28日（周日\n）", "2026年12月28日（（周日）", "2026年12月28日（周日<b>）",
                "2026年12月28日（" + "字".repeat(200) + "）", "2026年12月28日（见附件（一）及全部材料）");
        WeekdayFix stream = new WeekdayFix(WeekdayFix.Sources.ofTexts(TODAY, ""));
        assertEquals("2026年12月28日", stream.feed("2026年12月28日（周"));
        assertTrue(stream.feed("字".repeat(WeekdayFix.HOLD)).startsWith("（周字"), "gives up once it is too long");
    }

    @Test
    @DisplayName("真实回答原句重放：改对 16 处、去掉 50 处，其余不动；2027-01-05 那 6 份里 5 份改对，H1-02 括号里有别的话")
    void replayOfRealAnswers() throws Exception {
        Map<String, String> materials = new HashMap<>();
        List<String> rent = new ArrayList<>();
        int corrected = 0, removed = 0, lines = 0;
        for (String row : new String(getClass().getResourceAsStream("/weekday-fix/replay.tsv").readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
            if (row.startsWith("#")) continue;
            String[] f = row.split("\t", -1);
            if (f.length == 2) {
                materials.put(f[0], unescape(f[1]));
                continue;
            }
            String text = unescape(f[3]), want = f[4].equals("=") ? text : unescape(f[4]);
            assertEquals(want, fix(LocalDate.parse(f[1]), materials.get(f[2]), text), f[0]);
            lines++;
            int gone = brackets(text) - brackets(want), same = 0;
            removed += gone;
            if (!want.equals(text) && gone == 0) corrected++;
            if (f[0].startsWith("film-prep/rc5/res/phone-6") || f[0].contains("lease/")) assertEquals("=", f[4], "nothing was wrong there");
            if (f[0].startsWith("run-notes/") && !want.equals(text)) rent.add(f[0].replaceAll(".*/|\\.json", ""));
        }
        assertEquals(List.of("F1-09", "J2-3", "R1-05", "R1-06", "R1-08"), rent.stream().sorted().toList());
        assertEquals("223 lines, 15 corrected on their own, 50 removed", lines + " lines, " + corrected + " corrected on their own, " + removed + " removed");
    }

    private static int brackets(String s) {
        return s.length() - s.replaceAll("[（(]", "").length();
    }

    private static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') c = s.charAt(++i) == 'n' ? '\n' : s.charAt(i) == 't' ? '\t' : s.charAt(i);
            out.append(c);
        }
        return out.toString();
    }

    @Test
    @DisplayName("四百年里随便哪一天：改对的一定合日历，除括号外一个字不变")
    void everyCorrectionIsACalendarFact() {
        Random random = new Random(2662);
        for (int i = 0; i < 4_000; i++) {
            LocalDate day = LocalDate.of(1900, 1, 1).plusDays(random.nextInt(73_000));
            int said = random.nextInt(7);
            String head = day.getYear() + "年" + day.getMonthValue() + "月" + day.getDayOfMonth() + "日";
            assertEquals(head + "（周" + "一二三四五六日".charAt(day.getDayOfWeek().getValue() - 1) + "）开庭",
                    WeekdayFix.fix(head + "（周" + "一二三四五六日".charAt(said) + "）开庭", WeekdayFix.Sources.ofTexts(TODAY, "")));
        }
    }

    @Test
    @DisplayName("又长又怪的输入：时间与长度成正比，超过上限的部分原样放过")
    void longInputsStayFast() {
        String[] nasty = {"12月28日（周日）", "12月28日（周", "2026年", "<", "《", "\"", "12月28日 ", "December 28 (Sunday) ", "1", "（", "原文 ", " "};
        String big = "2026年12月27日（周日）12月28日".repeat(20_000);
        java.lang.management.ThreadMXBean cpu = java.lang.management.ManagementFactory.getThreadMXBean();   // 处理器时间：机器忙不忙都一样
        long start = cpu.getCurrentThreadCpuTime();
        for (String piece : nasty) {
            String text = piece.repeat(WeekdayFix.MAX_TEXT / piece.length() + 10);
            String out = WeekdayFix.fix(text, WeekdayFix.Sources.ofTexts(TODAY, big, piece.repeat(100_000 / piece.length())));
            assertTrue(out.endsWith(text.substring(text.length() - piece.length())), piece);
        }
        long ms = (cpu.getCurrentThreadCpuTime() - start) / 1_000_000;
        System.out.println("[WeekdayFix] " + nasty.length + " x " + WeekdayFix.MAX_TEXT + " chars: " + ms + " ms");
        assertTrue(ms < 30_000, ms + " ms");
    }
}
