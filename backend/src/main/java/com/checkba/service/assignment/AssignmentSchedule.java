// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;

/** 定时与日期临近交办的下一次触发时刻（本机时区的墙钟时间）。 */
public final class AssignmentSchedule {
    private AssignmentSchedule() {}

    /** 日期临近交办未指定时刻时的默认触发时间（上午 9 点，本地墙钟）。 */
    public static final String DEFAULT_DATE_TIME = "09:00";

    /** 严格晚于 after 的第一个时刻；不是定时交办返回 null。 */
    public static LocalDateTime nextAfter(String frequency, Integer dayOfWeek, String timeOfDay, LocalDateTime after) {
        if (frequency == null || timeOfDay == null || after == null) return null;
        LocalTime time = LocalTime.parse(timeOfDay);
        if (AssistantAssignment.DAILY.equals(frequency)) {
            LocalDateTime candidate = after.toLocalDate().atTime(time);
            return candidate.isAfter(after) ? candidate : candidate.plusDays(1);
        }
        if (AssistantAssignment.WEEKLY.equals(frequency) && dayOfWeek != null) {
            LocalDateTime candidate = after.toLocalDate()
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.of(dayOfWeek))).atTime(time);
            return candidate.isAfter(after) ? candidate : candidate.plusWeeks(1);
        }
        return null;
    }

    /**
     * 日期临近交办的触发时刻：{@code (targetDate - leadDays) at timeOfDay}（默认 09:00）。
     * 若当前已处在触发窗口内（{@code fireAt <= now <= targetDate}），仍返回该时刻以便引擎立即单次补跑。
     */
    public static LocalDateTime fireAtForDateApproaching(LocalDate targetDate, Integer leadDays, String timeOfDay) {
        if (targetDate == null || leadDays == null || leadDays < 0) return null;
        LocalTime time = (timeOfDay == null || timeOfDay.isBlank())
                ? LocalTime.parse(DEFAULT_DATE_TIME)
                : LocalTime.parse(timeOfDay);
        return targetDate.minusDays(leadDays).atTime(time);
    }

    public static LocalDateTime nextAfter(AssistantAssignment a, LocalDateTime after) {
        if (a == null || after == null) return null;
        if (AssistantAssignment.SCHEDULE.equals(a.getTriggerType())) {
            return nextAfter(a.getFrequency(), a.getDayOfWeek(), a.getTimeOfDay(), after);
        }
        if (AssistantAssignment.DATE_APPROACHING.equals(a.getTriggerType())) {
            if (a.getTargetDate() == null || a.getLeadDays() == null) return null;
            if (after.toLocalDate().isAfter(a.getTargetDate())) return null;
            return fireAtForDateApproaching(a.getTargetDate(), a.getLeadDays(), a.getTimeOfDay());
        }
        return null;
    }
}
