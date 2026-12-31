// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class BackgroundRetryTest {

    @Test
    void theWaitGrowsToACap() {
        BackgroundRetry retry = new BackgroundRetry(120_000, 600_000);
        assertArrayEquals(new long[]{120_000, 240_000, 480_000, 600_000, 600_000},
                LongStream.rangeClosed(1, 5).map(n -> retry.wait((int) n)).toArray());
        assertEquals(600_000, retry.wait(1_000));
    }

    @Test
    void aFailedRoundHoldsTheNextOneAndASuccessfulRoundDoesNot() {
        BackgroundRetry retry = new BackgroundRetry(120_000, 600_000);
        assertTrue(retry.due());
        retry.done(false);
        assertFalse(retry.due());
        retry.done(true);
        assertTrue(retry.due());
    }

    @Test
    void computersDoNotComeBackAtTheSameMoment() {
        long[] waits = LongStream.range(0, 1_000).map(i -> BackgroundRetry.spread(600_000)).toArray();
        long min = LongStream.of(waits).min().orElseThrow(), max = LongStream.of(waits).max().orElseThrow();
        assertTrue(min >= 300_000 && max <= 900_000, min + ".." + max);
        assertTrue(max - min > 300_000, "spread over minutes: " + min + ".." + max);
    }
}
