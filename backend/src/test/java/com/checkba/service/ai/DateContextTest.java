// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 当前时间段 + 日期与星期对照表（dev-board#2588）：给定时刻，逐项正确。 */
class DateContextTest {

    private static final List<String> ZH = List.of("一", "二", "三", "四", "五", "六", "日");
    private static final List<String> EN = List.of("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun");

    @Test
    void nowLineNamesWeekdayZoneAndOffset() {
        ZonedDateTime at = ZonedDateTime.of(2026, 12, 23, 2, 53, 7, 0, ZoneId.of("Asia/Shanghai"));
        assertEquals("2026年12月23日 02:53:07 (星期三)，时区 Asia/Shanghai（UTC+08:00）", DateContext.nowLine(at, false, true));
        assertEquals("December 22, 2026 13:53:07 (Tuesday), time zone America/New_York (UTC-05:00)",
                DateContext.nowLine(at.withZoneSameInstant(ZoneId.of("America/New_York")), true, true));
        assertTrue(DateContext.nowLine(at.withZoneSameInstant(ZoneId.of("Z")), true, true).endsWith("time zone UTC (UTC+00:00)"));
        assertEquals("2026年12月23日 02:53:07 (星期三)", DateContext.nowLine(at, false, false));
        assertEquals("December 23, 2026 02:53:07 (Wednesday)", DateContext.nowLine(at, true, false));
    }

    @Test
    void filmedWeekInChinese() {
        assertEquals("""

                  - 今天 2026-12-23（周三）；明天 2026-12-24（周四）；后天 2026-12-25（周五）；本周 2026-12-21（周一）至2026-12-27（周日）；下周 2026-12-28（周一）至2027-01-03（周日）。
                  - 日期与星期对照（每行一周，周一到周日）：
                上周（已过去）：2026-12-14(一) 12-15(二) 12-16(三) 12-17(四) 12-18(五) 12-19(六) 12-20(日)
                本周：2026-12-21(一，已过去) 12-22(二，已过去) 12-23(三，今天) 12-24(四，明天) 12-25(五，后天) 12-26(六) 12-27(日)
                下周：2026-12-28(一) 12-29(二) 12-30(三) 12-31(四) 2027-01-01(五) 01-02(六) 01-03(日)
                更晚：2027-01-04(一) 01-05(二) 01-06(三) 01-07(四) 01-08(五) 01-09(六) 01-10(日)
                更晚：2027-01-11(一) 01-12(二) 01-13(三) 01-14(四) 01-15(五) 01-16(六) 01-17(日)
                  - 说到星期与「明天 / 本周 / 下周」一律按上面这几行，不要自己推算。
                  - 「本周」只指本周这一行里的日子，之后的日子提到时写明「下周X」或「不在本周」；「下周X」只用于下周那一行。
                  - 「接下来一周 / 未来一周 / 未来七天 / 这几天往后一周」（the next week / next 7 days / coming week）指今天起的七天：2026-12-23（周三）至2026-12-29（周二）；「下周」（next week）指上面那个周一至周日。回答里写明所用的起止日期。""",
                DateContext.calendar(LocalDate.of(2026, 12, 23), false));
    }

    /** 跨月末的一周、跨年的一周、周日当天（中英文）。 */
    @Test
    void monthEndYearEndAndSunday() {
        String monthEnd = DateContext.calendar(LocalDate.of(2026, 12, 1), true);
        assertTrue(monthEnd.contains("Today 2026-12-01 (Tue); tomorrow 2026-12-02 (Wed); the day after tomorrow 2026-12-03 (Thu); "
                + "this week 2026-11-30 (Mon) to 2026-12-06 (Sun); next week 2026-12-07 (Mon) to 2026-12-13 (Sun)."), monthEnd);
        assertTrue(monthEnd.contains("\nThis week: 2026-11-30(Mon, past) 12-01(Tue, today) 12-02(Wed, tomorrow) 12-03(Thu, the day after tomorrow) 12-04(Fri) "), monthEnd);
        String yearEnd = DateContext.calendar(LocalDate.of(2026, 12, 31), true);
        assertTrue(yearEnd.contains("tomorrow 2027-01-01 (Fri)") && yearEnd.contains("this week 2026-12-28 (Mon) to 2027-01-03 (Sun)"), yearEnd);
        assertTrue(yearEnd.contains("12-31(Thu, today) 2027-01-01(Fri, tomorrow) 01-02(Sat, the day after tomorrow) 01-03(Sun)\nNext week: 2027-01-04(Mon)"), yearEnd);
        String sunday = DateContext.calendar(LocalDate.of(2027, 1, 3), false);
        assertTrue(sunday.contains("今天 2027-01-03（周日）；明天 2027-01-04（周一）"), sunday);
        // 周日当天：明天、后天落在下周那一行
        assertTrue(sunday.contains("\n本周：2026-12-28(一，已过去) ") && sunday.contains(" 01-03(日，今天)\n下周：2027-01-04(一，明天) 01-05(二，后天) 01-06(三) "), sunday);
        assertTrue(sunday.contains("本周 2026-12-28（周一）至2027-01-03（周日）；下周 2027-01-04（周一）至2027-01-10（周日）"), sunday);
    }

    @Test
    void leapDay() {
        String eve = DateContext.calendar(LocalDate.of(2028, 2, 28), false);
        assertTrue(eve.contains("明天 2028-02-29（周二）；后天 2028-03-01（周三）"), eve);
        assertTrue(DateContext.calendar(LocalDate.of(2028, 2, 29), true).contains("2028-02-28(Mon, past) 02-29(Tue, today) 03-01(Wed, tomorrow) 03-02(Thu, the day after tomorrow)"));
    }

    /** 四年里每一天都核一遍：35 格连续、星期对、第二行是本周、篇幅受控。 */
    @Test
    void everyCellMatchesTheCalendar() {
        Pattern cell = Pattern.compile("(?:(\\d{4})-)?(\\d{2})-(\\d{2})\\(([^),，]+)(?:(?:，|, )([^)]+))?\\)");
        for (LocalDate today = LocalDate.of(2026, 1, 1); today.getYear() < 2030; today = today.plusDays(1)) {
            for (boolean english : new boolean[] {false, true}) {
                String table = DateContext.table(today, english);
                assertTrue(table.length() <= 640, today + " " + table.length());
                assertTrue(table.split("\n")[1].contains(String.format("%02d-%02d(", today.getMonthValue(), today.getDayOfMonth())));
                assertTrue(table.split("\n")[1].startsWith(english ? "This week: " : "本周：") && table.split("\n")[2].startsWith(english ? "Next week: " : "下周："));
                LocalDate expected = null;
                int year = 0, cells = 0;
                for (Matcher m = cell.matcher(table); m.find(); cells++) {
                    if (m.group(1) != null) year = Integer.parseInt(m.group(1));
                    LocalDate date = LocalDate.of(year, Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
                    if (expected == null) assertEquals(DayOfWeek.MONDAY, date.getDayOfWeek());
                    else assertEquals(expected, date);
                    assertEquals((english ? EN : ZH).get(date.getDayOfWeek().getValue() - 1), m.group(4), date.toString());
                    if (cells >= 7) {   // 上周那一行整行标了「已过去」，格子里不再标
                        String mark = date.isBefore(today) ? (english ? "past" : "已过去") : date.equals(today) ? (english ? "today" : "今天")
                                : date.equals(today.plusDays(1)) ? (english ? "tomorrow" : "明天") : date.equals(today.plusDays(2)) ? (english ? "the day after tomorrow" : "后天") : null;
                        assertEquals(mark, m.group(5), today + " " + date);
                    }
                    expected = date.plusDays(1);
                }
                assertEquals(35, cells);
            }
        }
    }

    /** 与今天的关系由代码给：周日当天、跨年那一周、往年。 */
    @Test
    void relationToToday() {
        LocalDate wednesday = LocalDate.of(2026, 12, 23), sunday = LocalDate.of(2027, 1, 3);
        assertEquals("后天，本周", DateContext.relation(LocalDate.of(2026, 12, 25), wednesday, false));
        assertEquals("已过去，2 天前，本周", DateContext.relation(LocalDate.of(2026, 12, 21), wednesday, false));
        assertEquals("已过去，364 天前，去年", DateContext.relation(LocalDate.of(2025, 12, 24), wednesday, false));
        assertEquals("下周", DateContext.relation(LocalDate.of(2026, 12, 30), wednesday, false));
        assertEquals("更晚，不在本周或下周", DateContext.relation(LocalDate.of(2027, 1, 4), wednesday, false));
        assertEquals("tomorrow, next week", DateContext.relation(LocalDate.of(2027, 1, 4), sunday, true));
        assertEquals("past, 1 day ago", DateContext.relation(LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 21), true));
        assertEquals("已过去，1087 天前，2024 年", DateContext.relation(LocalDate.of(2024, 1, 1), wednesday, false));
        assertEquals("past, 3 days ago, this week, last year", DateContext.relation(LocalDate.of(2026, 12, 31), sunday, true));
    }


    /** 真实模型复验（各 30 题）：只要提示里提到文件写的星期与表不同，模型就开始推年份、说「与通知一致」。提示里一句都不说，由工具结果说。 */
    @Test
    void thePromptSaysNothingAboutAFilesWeekday() {
        LocalDate today = LocalDate.of(2026, 12, 23);
        String zh = DateContext.calendar(today, false), en = DateContext.calendar(today, true) + DateFacts.asked("What about January 8 and 2025-12-24?", today, true);
        assertTrue(!zh.contains("文件里") && !zh.contains("文件写") && !zh.contains("核对"), zh);
        assertTrue(!en.contains(" file") && !en.contains("verified"), en);
        assertTrue(zh.contains("说到星期与「明天 / 本周 / 下周」一律按上面这几行，不要自己推算。") && en.contains("from these lines; never work them out yourself."), "this one stays");
        assertTrue(en.codePoints().noneMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN), en);
    }

    /** dev-board#2844：接下来一周 = 今天起七天，下周 = 下一个周一至周日；日期与星期都写死，不拿被测代码算。 */
    @Test
    void theComingWeekStartsTodayAndNextWeekIsMondayToSunday() {
        String[][] cases = {
                // 今天, 接下来一周（中 / 英）, 下周（中 / 英）, 周五至周日才有的「今天到周日」（中 / 英）
                {"2026-12-23", "2026-12-23（周三）至2026-12-29（周二）", "2026-12-23 (Wed) to 2026-12-29 (Tue)",
                        "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)", null, null},
                {"2026-12-24", "2026-12-24（周四）至2026-12-30（周三）", "2026-12-24 (Thu) to 2026-12-30 (Wed)",
                        "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)", null, null},
                {"2026-12-25", "2026-12-25（周五）至2026-12-31（周四）", "2026-12-25 (Fri) to 2026-12-31 (Thu)",
                        "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)", "2026-12-25（周五）到2026-12-27（周日）", "2026-12-25 (Fri) to 2026-12-27 (Sun)"},
                {"2026-12-26", "2026-12-26（周六）至2027-01-01（周五）", "2026-12-26 (Sat) to 2027-01-01 (Fri)",
                        "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)", "2026-12-26（周六）到2026-12-27（周日）", "2026-12-26 (Sat) to 2026-12-27 (Sun)"},
                {"2026-12-27", "2026-12-27（周日）至2027-01-02（周六）", "2026-12-27 (Sun) to 2027-01-02 (Sat)",
                        "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)", "2026-12-27（周日）", "2026-12-27 (Sun)"},
                {"2026-12-28", "2026-12-28（周一）至2027-01-03（周日）", "2026-12-28 (Mon) to 2027-01-03 (Sun)",
                        "2027-01-04（周一）至2027-01-10（周日）", "2027-01-04 (Mon) to 2027-01-10 (Sun)", null, null}};
        for (String[] c : cases) {
            LocalDate today = LocalDate.parse(c[0]);
            String zh = DateContext.calendar(today, false), en = DateContext.calendar(today, true);
            assertTrue(zh.contains("「接下来一周 / 未来一周 / 未来七天 / 这几天往后一周」（the next week / next 7 days / coming week）指今天起的七天：" + c[1] + "；"), zh);
            assertTrue(en.contains("\"The next week / the next 7 days / the coming week\" means seven days starting today: " + c[2] + ". "), en);
            assertTrue(zh.contains("；下周 " + c[3] + "。") && zh.contains("「下周」（next week）指上面那个周一至周日。回答里写明所用的起止日期。"), zh);
            assertTrue(en.contains("; next week " + c[4] + ".") && en.contains("\"Next week\" without \"the\" is the Monday to Sunday above. State the dates of the range you used in the answer."), en);
            if (c[5] == null) {
                assertFalse(zh.contains("问「下周」时从今天查起") || en.contains("look from today on"), c[0]);
            } else {
                assertTrue(zh.endsWith("问「下周」时从今天查起：今天 " + c[5] + "到期的，每一项都另用一句话点出，没有就不提。"), zh);
                assertTrue(en.endsWith("look from today on: also name every item due from today, " + c[6] + ", in one line, if there are any."), en);
            }
        }
    }
}
