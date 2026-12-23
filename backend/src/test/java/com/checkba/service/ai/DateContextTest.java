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
                2026-12-14(一) 12-15(二) 12-16(三) 12-17(四) 12-18(五) 12-19(六) 12-20(日)
                12-21(一) 12-22(二) 12-23(三) 12-24(四) 12-25(五) 12-26(六) 12-27(日)
                12-28(一) 12-29(二) 12-30(三) 12-31(四) 2027-01-01(五) 01-02(六) 01-03(日)
                01-04(一) 01-05(二) 01-06(三) 01-07(四) 01-08(五) 01-09(六) 01-10(日)
                01-11(一) 01-12(二) 01-13(三) 01-14(四) 01-15(五) 01-16(六) 01-17(日)
                  - 说到星期与「明天 / 本周 / 下周」一律按上面这几行，不要自己推算。
                  - 文件里写的星期与对照表不一致时：给出日期，说明文件里写的是星期几，再说明按日历是星期几；不要为了迁就文件里的星期去改日期，也不要把文件里的星期当成自己的结论。""",
                DateContext.calendar(LocalDate.of(2026, 12, 23), false));
    }

    /** 跨月末的一周、跨年的一周、周日当天（中英文）。 */
    @Test
    void monthEndYearEndAndSunday() {
        String monthEnd = DateContext.calendar(LocalDate.of(2026, 12, 1), true);
        assertTrue(monthEnd.contains("Today 2026-12-01 (Tue); tomorrow 2026-12-02 (Wed); the day after tomorrow 2026-12-03 (Thu); "
                + "this week 2026-11-30 (Mon) to 2026-12-06 (Sun); next week 2026-12-07 (Mon) to 2026-12-13 (Sun)."), monthEnd);
        assertTrue(monthEnd.contains("\n11-30(Mon) 12-01(Tue) "), monthEnd);
        String yearEnd = DateContext.calendar(LocalDate.of(2026, 12, 31), true);
        assertTrue(yearEnd.contains("tomorrow 2027-01-01 (Fri)") && yearEnd.contains("this week 2026-12-28 (Mon) to 2027-01-03 (Sun)"), yearEnd);
        assertTrue(yearEnd.contains("12-31(Thu) 2027-01-01(Fri)"), yearEnd);
        String sunday = DateContext.calendar(LocalDate.of(2027, 1, 3), false);
        assertTrue(sunday.contains("今天 2027-01-03（周日）；明天 2027-01-04（周一）"), sunday);
        assertTrue(sunday.contains("本周 2026-12-28（周一）至2027-01-03（周日）；下周 2027-01-04（周一）至2027-01-10（周日）"), sunday);
    }

    @Test
    void leapDay() {
        String eve = DateContext.calendar(LocalDate.of(2028, 2, 28), false);
        assertTrue(eve.contains("明天 2028-02-29（周二）；后天 2028-03-01（周三）"), eve);
        assertTrue(DateContext.calendar(LocalDate.of(2028, 2, 29), true).contains("02-28(Mon) 02-29(Tue) 03-01(Wed)"));
    }

    /** 四年里每一天都核一遍：35 格连续、星期对、第二行是本周、篇幅受控。 */
    @Test
    void everyCellMatchesTheCalendar() {
        Pattern cell = Pattern.compile("(?:(\\d{4})-)?(\\d{2})-(\\d{2})\\(([^)]+)\\)");
        for (LocalDate today = LocalDate.of(2026, 1, 1); today.getYear() < 2030; today = today.plusDays(1)) {
            for (boolean english : new boolean[] {false, true}) {
                String table = DateContext.table(today, english);
                assertTrue(table.length() <= 400, today + " " + table.length());
                assertTrue(table.split("\n")[1].contains(String.format("%02d-%02d(", today.getMonthValue(), today.getDayOfMonth())));
                LocalDate expected = null;
                int year = 0, cells = 0;
                for (Matcher m = cell.matcher(table); m.find(); cells++) {
                    if (m.group(1) != null) year = Integer.parseInt(m.group(1));
                    LocalDate date = LocalDate.of(year, Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
                    if (expected == null) assertEquals(DayOfWeek.MONDAY, date.getDayOfWeek());
                    else assertEquals(expected, date);
                    assertEquals((english ? EN : ZH).get(date.getDayOfWeek().getValue() - 1), m.group(4), date.toString());
                    expected = date.plusDays(1);
                }
                assertEquals(35, cells);
            }
        }
    }
}
