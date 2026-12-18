// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;

import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;

/** 定时交办的下一次时刻（本机时区的墙钟时间）。 */
public final class AssignmentSchedule {
    private AssignmentSchedule() {}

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

    public static LocalDateTime nextAfter(AssistantAssignment a, LocalDateTime after) {
        if (!AssistantAssignment.SCHEDULE.equals(a.getTriggerType())) return null;
        return nextAfter(a.getFrequency(), a.getDayOfWeek(), a.getTimeOfDay(), after);
    }
}
