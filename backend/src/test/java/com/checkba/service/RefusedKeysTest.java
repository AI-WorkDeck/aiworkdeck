// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class RefusedKeysTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final RefusedKeys refused = new RefusedKeys(Duration.ofMinutes(10), now::get);

    @Test
    void theDigestHidesTheKeyAndDependsOnTheSourceAndTheProcess() {
        String digest = refused.digest("198.51.100.9", "awdk_a");
        assertTrue(digest.matches("[0-9a-f]{64}"));
        assertEquals(digest, refused.digest("198.51.100.9", "awdk_a"));
        assertNotEquals(digest, refused.digest("203.0.113.7", "awdk_a"));
        assertNotEquals(digest, new RefusedKeys(Duration.ofMinutes(10), now::get).digest("198.51.100.9", "awdk_a"));
    }

    @Test
    void oneSourceKeepsALimitedNumberAndMakesRoomWhenTheyExpire() {
        for (int i = 0; i < RefusedKeys.MAX_PER_SOURCE; i++) assertTrue(refused.remember("a", "d" + i));
        assertFalse(refused.remember("a", "one more"));
        assertEquals(RefusedKeys.Turn.ASK, refused.begin("a", "one more"));
        assertTrue(refused.remember("b", "one more"), "别的来源不受影响");
        now.addAndGet(Duration.ofMinutes(10).toMillis());
        assertTrue(refused.remember("a", "one more"));
        assertEquals(2, refused.size(), "a 的旧记录已清，b 的还没轮到");
    }

    @Test
    void theWholeTableHasALimit() {
        for (int i = 0; i < RefusedKeys.MAX_TOTAL; i++) assertTrue(refused.remember("s" + i, "d"));
        assertFalse(refused.remember("new", "d"));
        assertEquals(RefusedKeys.MAX_TOTAL, refused.size());
        now.addAndGet(Duration.ofMinutes(10).toMillis());
        assertTrue(refused.remember("new", "d"));
        assertEquals(1, refused.size());
    }

    /** 前一次没得出「无效」，排队的下一个自己去问，不沿用别人的失败。 */
    @Test
    void theNextInLineAsksWhenTheFirstGotNoAnswer() throws Exception {
        assertEquals(RefusedKeys.Turn.ASK, refused.begin("a", "d"));
        var second = CompletableFuture.supplyAsync(() -> refused.begin("a", "d"));
        Thread.sleep(100);
        assertFalse(second.isDone());
        refused.done("d");
        assertEquals(RefusedKeys.Turn.ASK, second.get(5, TimeUnit.SECONDS));
    }

    /** 前一次没得出结果、换下一个去问以后，还在排队的人照旧占着位置，满了马上回「忙」。 */
    @Test
    void theQueueStaysLimitedAfterTheNextOneTakesOver() throws Exception {
        assertEquals(RefusedKeys.Turn.ASK, refused.begin("a", "d"));
        var threads = Executors.newCachedThreadPool();
        try {
            CompletionService<RefusedKeys.Turn> line = new ExecutorCompletionService<>(threads);
            for (int i = 0; i < RefusedKeys.MAX_WAITING; i++) line.submit(() -> refused.begin("a", "d"));
            untilWaiting(RefusedKeys.MAX_WAITING);
            refused.done("d");
            assertEquals(RefusedKeys.Turn.ASK, line.poll(5, TimeUnit.SECONDS).get());
            Thread.sleep(200);
            assertEquals(RefusedKeys.MAX_WAITING - 1, refused.waiting("a"));
            line.submit(() -> refused.begin("a", "d"));
            untilWaiting(RefusedKeys.MAX_WAITING);
            assertEquals(RefusedKeys.Turn.BUSY, refused.begin("a", "d"));
            refused.remember("a", "d");
            refused.done("d");
            for (int i = 0; i < RefusedKeys.MAX_WAITING; i++) {
                assertEquals(RefusedKeys.Turn.REFUSED, line.poll(5, TimeUnit.SECONDS).get());
            }
            threads.shutdown();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
        assertEquals(0, refused.waiting("a"));
    }

    /** 同一来源换着不同的 Key 来，每份都有人在问、有人在等，等的人合起来也不超过上限；别的来源不受影响。 */
    @Test
    void differentKeysFromOneSourceShareOneQueue() throws Exception {
        int keys = RefusedKeys.MAX_PER_SOURCE;
        for (int k = 0; k < keys; k++) assertEquals(RefusedKeys.Turn.ASK, refused.begin("a", "d" + k));
        var threads = Executors.newCachedThreadPool();
        try {
            CompletionService<RefusedKeys.Turn> line = new ExecutorCompletionService<>(threads);
            int more = 80 * keys;
            for (int i = 0; i < more; i++) {
                String digest = "d" + i % keys;
                line.submit(() -> refused.begin("a", digest));
            }
            for (int i = 0; i < more - RefusedKeys.MAX_WAITING; i++) {
                var turn = line.poll(5, TimeUnit.SECONDS);
                assertNotNull(turn, "只有 " + i + " 个马上得到回话，还有 " + refused.waiting("a") + " 个在等");
                assertEquals(RefusedKeys.Turn.BUSY, turn.get());
            }
            assertEquals(RefusedKeys.MAX_WAITING, refused.waiting("a"));
            assertEquals(RefusedKeys.Turn.ASK, refused.begin("b", "other"));
            var elsewhere = threads.submit(() -> refused.begin("b", "other"));
            Thread.sleep(100);
            assertFalse(elsewhere.isDone(), "别的来源照常排队");
            refused.remember("b", "other");
            refused.done("other");
            assertEquals(RefusedKeys.Turn.REFUSED, elsewhere.get(5, TimeUnit.SECONDS));
            for (int k = 0; k < keys; k++) {
                refused.remember("a", "d" + k);
                refused.done("d" + k);
            }
            threads.shutdown();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
        assertEquals(0, refused.waiting("a"));
    }

    private void untilWaiting(int people) throws InterruptedException {
        for (int i = 0; i < 1_000 && refused.waiting("a") < people; i++) Thread.sleep(5);
        assertEquals(people, refused.waiting("a"));
    }
}
