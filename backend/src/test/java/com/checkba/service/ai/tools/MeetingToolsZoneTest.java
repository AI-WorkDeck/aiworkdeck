// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 按日期筛会议：一场会算哪一天，跟 UserClock 的时区走（dev-board#2588）。 */
class MeetingToolsZoneTest {
    @Test
    void meetingDayFollowsTheUsersZone() {
        String start = "2026-12-24T08:00:00+08:00";
        assertEquals(LocalDate.of(2026, 12, 24), MeetingTools.parseTencentDay(start, ZoneId.of("Asia/Shanghai")));
        assertEquals(LocalDate.of(2026, 12, 23), MeetingTools.parseTencentDay(start, ZoneId.of("America/New_York")));
        assertEquals(LocalDate.of(2026, 12, 23), MeetingTools.parseTencentDay("1798070400", ZoneId.of("America/New_York")));
        assertEquals(LocalDate.of(2026, 12, 24), MeetingTools.parseTencentDay("2026-12-24 08:00", ZoneId.of("America/New_York")));
    }
}
