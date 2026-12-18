// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AssignmentScheduleTest {

    // 2026-12-16 is a Wednesday
    @Test
    void dailyIsTodayIfStillAheadOtherwiseTomorrow() {
        assertEquals(LocalDateTime.of(2026, 12, 16, 9, 0),
                AssignmentSchedule.nextAfter("DAILY", null, "09:00", LocalDateTime.of(2026, 12, 16, 8, 30)));
        assertEquals(LocalDateTime.of(2026, 12, 17, 9, 0),
                AssignmentSchedule.nextAfter("DAILY", null, "09:00", LocalDateTime.of(2026, 12, 16, 9, 0)));
        assertEquals(LocalDateTime.of(2027, 1, 1, 9, 0),
                AssignmentSchedule.nextAfter("DAILY", null, "09:00", LocalDateTime.of(2026, 12, 31, 23, 59)));
    }

    @Test
    void weeklyFindsTheNextMatchingWeekday() {
        // Wednesday 08:00, target Wednesday 09:00 -> same day
        assertEquals(LocalDateTime.of(2026, 12, 16, 9, 0),
                AssignmentSchedule.nextAfter("WEEKLY", 3, "09:00", LocalDateTime.of(2026, 12, 16, 8, 0)));
        // Wednesday 09:00 exactly -> a week later
        assertEquals(LocalDateTime.of(2026, 12, 23, 9, 0),
                AssignmentSchedule.nextAfter("WEEKLY", 3, "09:00", LocalDateTime.of(2026, 12, 16, 9, 0)));
        // Thursday, target Wednesday -> next Wednesday
        assertEquals(LocalDateTime.of(2026, 12, 23, 9, 0),
                AssignmentSchedule.nextAfter("WEEKLY", 3, "09:00", LocalDateTime.of(2026, 12, 17, 10, 0)));
        // Sunday 23:00, target Monday 08:30 -> the next day across the week boundary
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 30),
                AssignmentSchedule.nextAfter("WEEKLY", 1, "08:30", LocalDateTime.of(2026, 12, 20, 23, 0)));
        // Monday after the time, target Sunday -> six days later
        assertEquals(LocalDateTime.of(2026, 12, 27, 18, 0),
                AssignmentSchedule.nextAfter("WEEKLY", 7, "18:00", LocalDateTime.of(2026, 12, 21, 19, 0)));
    }
}
