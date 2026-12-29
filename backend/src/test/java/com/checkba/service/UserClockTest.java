// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

/** 「用户此刻的时间」两档（dev-board#2588）：桌面用电脑的系统时区，服务器按站点。 */
class UserClockTest {

    /** 北京 12 月 24 日凌晨 = 纽约 12 月 23 日中午 = UTC 12 月 23 日。 */
    private static final Clock AT = Clock.fixed(Instant.parse("2026-12-23T17:30:00Z"), ZoneOffset.UTC);

    private static void withSystemZone(String zone, Runnable body) {
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            body.run();
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void desktopUsesTheComputersZone() {
        withSystemZone("America/New_York", () -> {
            for (String site : new String[] {"cn", "intl"}) {
                UserClock desktop = new UserClock(true, site, AT);
                assertEquals(ZoneId.of("America/New_York"), desktop.zone());
                assertEquals(LocalDate.of(2026, 12, 23), desktop.now().toLocalDate());
                assertFalse(desktop.zoneMayLeaveThisComputer());
            }
        });
    }

    @Test
    void serverFollowsTheSiteNeverItsOwnZone() {
        withSystemZone("Europe/Berlin", () -> {
            assertEquals(ZoneId.of("Asia/Shanghai"), new UserClock(false, "cn", AT).zone());
            assertEquals(ZoneOffset.UTC, new UserClock(false, "intl", AT).zone());
            assertEquals(LocalDate.of(2026, 12, 24), new UserClock(false, "cn", AT).now().toLocalDate());
            assertEquals(LocalDate.of(2026, 12, 23), new UserClock(false, "intl", AT).now().toLocalDate());
        });
    }
}
