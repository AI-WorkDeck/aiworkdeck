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
                    + "\n  - Take weekdays and \"tomorrow / this week / next week\" from these lines; never work them out yourself."
                    + "\n  - \"This week\" means only the days on the \"This week\" line; for any later day say \"next week\" or \"not this week\". \"Next week\" is only for the \"Next week\" line."
                    + comingWeek(today, monday.plusWeeks(1), true);
        }
        return "\n  - 今天 " + day(today, false) + "；明天 " + day(today.plusDays(1), false)
                + "；后天 " + day(today.plusDays(2), false)
                + "；本周 " + week(monday, false) + "；下周 " + week(monday.plusWeeks(1), false) + "。"
                + "\n  - 日期与星期对照（每行一周，周一到周日）：\n" + table(today, false)
                + "\n  - 说到星期与「明天 / 本周 / 下周」一律按上面这几行，不要自己推算。"
                + "\n  - 「本周」只指本周这一行里的日子，之后的日子提到时写明「下周X」或「不在本周」；「下周X」只用于下周那一行。"
                + comingWeek(today, monday.plusWeeks(1), false);
    }

    /**
     * 「接下来一周」与「下周」是两段日子（dev-board#2844，负责人裁定）：前者从今天起七天，后者是下一个周一至周日。
     * 周五、周六、周日问「下周」，今天到周日到期的也要点出来，所以只在这三天多一句；写明「今天」和「每一项」，不然模型会漏掉今天到期的。
     * 中文段带上英文说法：手机个人助理不论提问语言都用中文段。
     */
    private static String comingWeek(LocalDate today, LocalDate nextMonday, boolean english) {
        boolean weekendAhead = today.getDayOfWeek().getValue() >= DayOfWeek.FRIDAY.getValue();
        String untilSunday = day(today, english) + (today.equals(nextMonday.minusDays(1)) ? "" : (english ? " to " : "到") + day(nextMonday.minusDays(1), english));
        String range = day(today, english) + (english ? " to " : "至") + day(today.plusDays(6), english);
        if (english) {
            return "\n  - \"The next week / the next 7 days / the coming week\" means seven days starting today: " + range
                    + ". \"Next week\" without \"the\" is the Monday to Sunday above. State the dates of the range you used in the answer."
                    + (weekendAhead ? " Asked about \"next week\", look from today on: also name every item due from today, " + untilSunday + ", in one line, if there are any." : "");
        }
        return "\n  - 「接下来一周 / 未来一周 / 未来七天 / 这几天往后一周」（the next week / next 7 days / coming week）指今天起的七天：" + range
                + "；「下周」（next week）指上面那个周一至周日。回答里写明所用的起止日期。"
                + (weekendAhead ? "问「下周」时从今天查起：今天 " + untilSunday + "到期的，每一项都另用一句话点出，没有就不提。" : "");
    }

    /** 每周一行：行首标上周 / 本周 / 下周 / 更晚，今天、明天、后天直接标在那一天上；年份写在每行第一格与跨年那一格。 */
    static String table(LocalDate today, boolean english) {
        LocalDate day = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
        String[] rows = english ? new String[] {"Last week (past)", "This week", "Next week", "Later", "Later"}
                : new String[] {"上周（已过去）", "本周", "下周", "更晚", "更晚"};
        StringBuilder out = new StringBuilder();
        for (int week = 0; week < WEEKS; week++) {
            out.append(week == 0 ? "" : "\n").append(rows[week]).append(english ? ": " : "：");
            int year = 0;
            for (int i = 0; i < 7; i++, day = day.plusDays(1)) {
                if (i > 0) out.append(' ');
                if (day.getYear() != year) out.append(year = day.getYear()).append('-');
                String near = week == 0 ? null : day.isBefore(today) ? (english ? "past" : "已过去") : near(day, today, english);
                out.append(String.format("%02d-%02d(%s%s)", day.getMonthValue(), day.getDayOfMonth(), name(day, english),
                        near == null ? "" : (english ? ", " : "，") + near));
            }
        }
        return out.toString();
    }

    /**
     * 这一天与今天的关系，由代码给：今天 / 明天 / 后天，本周 / 下周，再往后是更晚；过去的写明几天前、是不是往年
     * （复验里模型把去年 12 月 24 日已付的款排进了本周）。
     */
    public static String relation(LocalDate date, LocalDate today, boolean english) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        String week = date.isBefore(monday) ? null : date.isBefore(monday.plusWeeks(1)) ? (english ? "this week" : "本周")
                : date.isBefore(monday.plusWeeks(2)) ? (english ? "next week" : "下周") : null;
        String comma = english ? ", " : "，";
        if (date.isBefore(today)) {
            long days = java.time.temporal.ChronoUnit.DAYS.between(date, today);
            int years = today.getYear() - date.getYear();
            return (english ? "past, " + days + (days == 1 ? " day ago" : " days ago") : "已过去，" + days + " 天前")
                    + (week == null ? "" : comma + week)
                    + (years == 0 ? "" : comma + (years == 1 ? (english ? "last year" : "去年") : (english ? "in " + date.getYear() : date.getYear() + " 年")));
        }
        String near = near(date, today, english);
        if (near == null) return week != null ? week : english ? "later than next week" : "更晚，不在本周或下周";
        return week == null ? near : near + comma + week;
    }

    private static String near(LocalDate date, LocalDate today, boolean english) {
        if (date.equals(today)) return english ? "today" : "今天";
        if (date.equals(today.plusDays(1))) return english ? "tomorrow" : "明天";
        if (date.equals(today.plusDays(2))) return english ? "the day after tomorrow" : "后天";
        return null;
    }

    private static String week(LocalDate monday, boolean english) {
        return day(monday, english) + (english ? " to " : "至") + day(monday.plusDays(6), english);
    }

    static String day(LocalDate date, boolean english) {
        return english ? date + " (" + name(date, true) + ")" : date + "（周" + name(date, false) + "）";
    }

    private static String name(LocalDate date, boolean english) {
        return (english ? EN : ZH)[date.getDayOfWeek().getValue() - 1];
    }
}
