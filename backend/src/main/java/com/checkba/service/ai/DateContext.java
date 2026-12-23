// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;

/**
 * 给模型看的「现在 + 日历」（dev-board#2588）。模型自己推星期会错（把 12 月 24 日周四说成周三），所以星期、
 * 「明天 / 本周 / 下周」都由这里按日历算好。纯函数：给定时刻（带时区）与语言，输出固定。
 */
public final class DateContext {

    private static final String[] ZH = {"一", "二", "三", "四", "五", "六", "日"};
    private static final String[] EN = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    /** 上周、本周、之后三周。 */
    private static final int WEEKS = 5;

    private DateContext() {
    }

    /**
     * 当前时间那一行的值：日期、时刻、星期，{@code withZone} 时加时区名与偏移。
     * 桌面不加：提示词会出这台电脑（{@link com.checkba.service.UserClock#zoneMayLeaveThisComputer}）。
     */
    public static String nowLine(ZonedDateTime now, boolean english, boolean withZone) {
        String time = now.format(english ? DateTimeFormatter.ofPattern("MMMM d, yyyy HH:mm:ss (EEEE)", Locale.ENGLISH)
                : DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm:ss (EEEE)", Locale.CHINESE));
        if (!withZone) return time;
        String offset = "UTC" + ("Z".equals(now.getOffset().getId()) ? "+00:00" : now.getOffset().getId());
        String zone = "Z".equals(now.getZone().getId()) ? "UTC" : now.getZone().getId();
        return time + (english ? ", time zone " + zone + " (" + offset + ")" : "，时区 " + zone + "（" + offset + "）");
    }

    /** 相对日期、日期与星期对照表、用法。以换行开头，接在当前时间那一行下面。 */
    public static String calendar(LocalDate today, boolean english) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        if (english) {
            return "\n  - Today " + day(today, true) + "; tomorrow " + day(today.plusDays(1), true)
                    + "; the day after tomorrow " + day(today.plusDays(2), true)
                    + "; this week " + week(monday, true) + "; next week " + week(monday.plusWeeks(1), true) + "."
                    + "\n  - Calendar (one week per line, Monday to Sunday):\n" + table(today, true)
                    + "\n  - Take weekdays and \"tomorrow / this week / next week\" from these lines; never work them out yourself.";
        }
        return "\n  - 今天 " + day(today, false) + "；明天 " + day(today.plusDays(1), false)
                + "；后天 " + day(today.plusDays(2), false)
                + "；本周 " + week(monday, false) + "；下周 " + week(monday.plusWeeks(1), false) + "。"
                + "\n  - 日期与星期对照（每行一周，周一到周日）：\n" + table(today, false)
                + "\n  - 说到星期与「明天 / 本周 / 下周」一律按上面这几行，不要自己推算。";
    }

    /** 对照表的第一天：上周一。 */
    private static LocalDate firstDay(LocalDate today) {
        return today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
    }

    /** 落在对照表里的日子；{@link WeekdayCheck} 在这个范围里只认最近那一次，范围外今年也算对。 */
    static boolean inTable(LocalDate date, LocalDate today) {
        LocalDate first = firstDay(today);
        return !date.isBefore(first) && date.isBefore(first.plusWeeks(WEEKS));
    }

    /** 每周一行；年份只写在第一格与跨年那一格。 */
    static String table(LocalDate today, boolean english) {
        LocalDate day = firstDay(today);
        StringBuilder out = new StringBuilder();
        int year = 0;
        for (int i = 0; i < WEEKS * 7; i++, day = day.plusDays(1)) {
            if (i > 0) out.append(i % 7 == 0 ? '\n' : ' ');
            if (day.getYear() != year) out.append(year = day.getYear()).append('-');
            out.append(String.format("%02d-%02d(%s)", day.getMonthValue(), day.getDayOfMonth(), name(day, english)));
        }
        return out.toString();
    }

    private static String week(LocalDate monday, boolean english) {
        return day(monday, english) + (english ? " to " : "至") + day(monday.plusDays(6), english);
    }

    private static String day(LocalDate date, boolean english) {
        return english ? date + " (" + name(date, true) + ")" : date + "（周" + name(date, false) + "）";
    }

    private static String name(LocalDate date, boolean english) {
        return (english ? EN : ZH)[date.getDayOfWeek().getValue() - 1];
    }
}
