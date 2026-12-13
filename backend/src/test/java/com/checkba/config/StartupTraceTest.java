// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.metrics.buffering.BufferingApplicationStartup;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class StartupTraceTest {
    /** Steps get fixed durations from a hand-advanced clock: no wall-clock sleep, so a slow runner cannot reorder them. */
    private static final class StepClock extends Clock {
        Instant now = Instant.EPOCH;
        void advance(long ms) { now = now.plus(Duration.ofMillis(ms)); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    @Test void slowestStepsComeFirstWithTheirTags() throws Exception {
        var clock = new StepClock();
        // the Clock constructor is package-private in Spring Boot
        var ctor = BufferingApplicationStartup.class.getDeclaredConstructor(int.class, Clock.class);
        ctor.setAccessible(true);
        BufferingApplicationStartup startup = ctor.newInstance(100, clock);
        var fast = startup.start("fast");
        clock.advance(5);
        fast.end();
        var slow = startup.start("spring.beans.instantiate").tag("beanName", "entityManagerFactory");
        clock.advance(30);
        slow.end();
        var other = startup.start("other");
        clock.advance(1);
        other.end();
        var events = startup.drainBufferedTimeline().getEvents();
        String out = StartupTrace.format(events, 2);
        assertTrue(StartupTrace.totals(events, 1).endsWith("x1     spring.beans.instantiate"), StartupTrace.totals(events, 1));
        String[] lines = out.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].endsWith("spring.beans.instantiate [beanName=entityManagerFactory]"), lines[0]);
        assertTrue(Long.parseLong(lines[0].trim().split(" ")[0]) >= 30, lines[0]);
    }
}
