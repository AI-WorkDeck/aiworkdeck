// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.metrics.buffering.BufferingApplicationStartup;

import static org.junit.jupiter.api.Assertions.*;

class StartupTraceTest {
    @Test void slowestStepsComeFirstWithTheirTags() throws Exception {
        var startup = new BufferingApplicationStartup(100);
        startup.start("fast").end();
        var slow = startup.start("spring.beans.instantiate").tag("beanName", "entityManagerFactory");
        Thread.sleep(30);
        slow.end();
        startup.start("other").end();
        var events = startup.drainBufferedTimeline().getEvents();
        String out = StartupTrace.format(events, 2);
        assertTrue(StartupTrace.totals(events, 1).endsWith("x1     spring.beans.instantiate"), StartupTrace.totals(events, 1));
        String[] lines = out.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].endsWith("spring.beans.instantiate [beanName=entityManagerFactory]"), lines[0]);
        assertTrue(Long.parseLong(lines[0].trim().split(" ")[0]) >= 30, lines[0]);
    }
}
