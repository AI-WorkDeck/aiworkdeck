// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 手机指令在电脑上的有效期（dev-board#1918）：时钟、睡眠和路上的耽搁都是替身。 */
class RelayDeadlineTest {

    private static final long HOUR = 3_600_000;

    private final AtomicLong wall = new AtomicLong(1_800_000_000_000L);
    private final AtomicLong mono = new AtomicLong(77_000_000_000L);
    private final AtomicLong wakes = new AtomicLong();

    private RelayDeadline start() {
        return RelayDeadline.startingNow(wall::get, mono::get, wakes::get);
    }

    private void pass(long wallMs, long monoMs) {
        wall.addAndGet(wallMs);
        mono.addAndGet(monoMs * 1_000_000);
    }

    @Test
    void lastsExactlyAsLongAsTheCloudSaid() {
        RelayDeadline d = start().allowing(5_000);
        pass(4_999, 4_999);
        assertFalse(d.expired());
        assertDoesNotThrow(d::check);
        pass(1, 1);
        assertTrue(d.expired());
        assertEquals(MobileAssistantRelayException.COMMAND_EXPIRED,
                assertThrows(MobileAssistantRelayException.class, d::check).getKind());
    }

    @Test
    void anOlderCloudSaysNothingAndGetsThirtySeconds() {
        RelayDeadline d = start();
        pass(29_999, 29_999);
        assertFalse(d.expired());
        pass(1, 1);
        assertTrue(d.expired());
    }

    /** 有的系统上单调时钟在睡眠时不走，也有照走的。 */
    @Test
    void hoursOfSleepAreExpiredWhicheverClockStoodStill() {
        RelayDeadline monoStopped = start();
        pass(5 * HOUR, 3);
        assertTrue(monoStopped.expired());
        RelayDeadline bothRan = start();
        pass(5 * HOUR, 5 * HOUR);
        assertTrue(bothRan.expired());
    }

    /** 只睡了一小会儿、两只钟看不出来：收到过唤醒通知就不执行。 */
    @Test
    void anyWakeInBetweenIsExpired() {
        RelayDeadline d = start();
        wakes.incrementAndGet();
        assertTrue(d.expired());
        assertFalse(start().expired(), "the next command is not affected");
    }

    @Test
    void aClockMovedWhileTheCommandIsHereIsExpired() {
        for (long moved : new long[]{HOUR, -HOUR, 2_001, -2_001}) {
            RelayDeadline d = start();
            pass(moved, 0);
            assertTrue(d.expired(), "moved " + moved);
        }
        RelayDeadline slewed = start();
        pass(1_000 + 500, 1_000); // 对时的微调不算
        assertFalse(slewed.expired());
    }

    /** 电脑的钟本来就快或慢几小时，不影响：只看过了多久。 */
    @Test
    void aClockThatIsSimplyWrongDoesNotMatter() {
        for (long off : new long[]{6 * HOUR, -6 * HOUR}) {
            wall.addAndGet(off);
            RelayDeadline d = start().allowing(10_000);
            pass(9_000, 9_000);
            assertFalse(d.expired());
            pass(1_000, 1_000);
            assertTrue(d.expired());
        }
    }

    @Test
    void aRemainingTimeThatMakesNoSenseNeverLengthensIt() {
        assertTrue(start().allowing(0).expired());
        assertTrue(start().allowing(-1).expired());
        RelayDeadline d = start().allowing(Long.MAX_VALUE);
        pass(30_000, 30_000);
        assertTrue(d.expired());
    }
}
