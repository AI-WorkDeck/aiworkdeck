// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailedAttemptLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(10);
    private static final Duration LOCKOUT = Duration.ofMinutes(10);

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final FailedAttemptLimiter limiter = new FailedAttemptLimiter(3, WINDOW, LOCKOUT, now::get);

    private ReservedAttempt reserve(String account) {
        return limiter.reserve("k", account, () -> new IllegalStateException("locked"), () -> new IllegalStateException("busy"));
    }

    private void fail(String account) {
        reserve(account).keep();
    }

    private Map<?, ?> states() {
        return (Map<?, ?>) ReflectionTestUtils.getField(limiter, "states");
    }

    @Test
    void locksAtTheLimitAndStartsAfreshAfterwards() {
        fail("a");
        fail("b");
        assertFalse(limiter.isLocked("k"));
        fail(null);
        assertTrue(limiter.isLocked("k"));
        assertEquals("locked", assertThrows(IllegalStateException.class, () -> reserve("a")).getMessage());
        assertFalse(limiter.isLocked("other"));
        now.addAndGet(LOCKOUT.toMillis());
        fail("a");
        fail("a");
        assertFalse(limiter.isLocked("k"));
    }

    /** 别处记着的失败也算进上限，同一个账号不重复算；锁上以后才出结果的那一份不把锁往后延。 */
    @Test
    void failuresKnownElsewhereCountTowardsTheLimit() {
        var elsewhere = new java.util.HashSet<String>();
        java.util.function.Function<String, ReservedAttempt> take = account -> limiter.reserve("k", account, () -> elsewhere,
                () -> new IllegalStateException("locked"), () -> new IllegalStateException("busy"));
        ReservedAttempt first = take.apply("a"), second = take.apply("b"), slow = take.apply("c");
        elsewhere.addAll(java.util.Set.of("a", "x"));
        first.keepOnce();
        assertFalse(limiter.isLocked("k"), "a 只算一次，加上 x 是两份");
        second.keepOnce();
        assertEquals(LOCKOUT.toMillis(), limiter.lockedMillis("k"));
        now.addAndGet(5_000);
        slow.keepOnce();
        assertEquals(LOCKOUT.toMillis() - 5_000, limiter.lockedMillis("k"));
    }

    @Test
    void oldFailuresExpire() {
        fail("a");
        fail("a");
        now.addAndGet(WINDOW.toMillis() + 1);
        fail("a");
        fail("a");
        assertFalse(limiter.isLocked("k"));
        fail("a");
        assertTrue(limiter.isLocked("k"));
    }

    @Test
    void aSuccessClearsItsOwnAccountAndOnlyTheFirstOutcomeCounts() {
        fail("a");
        fail("b");
        ReservedAttempt mine = reserve("a");
        mine.succeed();
        mine.keep();
        mine.close();
        fail("a");
        assertFalse(limiter.isLocked("k"), "b 一次、a 一次");
        reserve(null).succeed();
        fail("a");
        assertTrue(limiter.isLocked("k"), "认不出账号的成功不清别人的");
    }

    @Test
    void nothingIsKeptForAnAddressWithoutFailures() {
        reserve("a").succeed();
        reserve(null).close();
        assertTrue(states().isEmpty());
        fail("a");
        reserve("a").succeed();
        assertTrue(states().isEmpty());
    }

    @Test
    void aWaitingAttemptGoesOnAsSoonAsAnotherEnds() throws Exception {
        List<ReservedAttempt> held = new ArrayList<>(List.of(reserve("a"), reserve("b"), reserve("c")));
        var next = CompletableFuture.supplyAsync(() -> reserve("d"));
        assertThrows(java.util.concurrent.TimeoutException.class, () -> next.get(200, TimeUnit.MILLISECONDS));
        held.remove(0).close();
        next.get(5, TimeUnit.SECONDS).close();

        held.add(reserve("e"));
        var last = CompletableFuture.supplyAsync(() -> reserve("f"));
        assertThrows(java.util.concurrent.TimeoutException.class, () -> last.get(200, TimeUnit.MILLISECONDS));
        held.forEach(ReservedAttempt::keep);
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> last.get(5, TimeUnit.SECONDS));
        assertEquals("locked", e.getCause().getMessage());
    }

    @Test
    void onlySoManyWaitForOneAddress() throws Exception {
        List<ReservedAttempt> held = List.of(reserve("a"), reserve("b"), reserve("c"));
        List<Thread> waiting = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Thread t = new Thread(() -> reserve("w").close());
            t.start();
            waiting.add(t);
        }
        for (Thread t : waiting)
            while (t.getState() != Thread.State.TIMED_WAITING) Thread.sleep(5);
        assertEquals("busy", assertThrows(IllegalStateException.class, () -> reserve("x")).getMessage());
        held.forEach(ReservedAttempt::close);
        for (Thread t : waiting) t.join(5_000);
        assertTrue(states().isEmpty());
    }
}
