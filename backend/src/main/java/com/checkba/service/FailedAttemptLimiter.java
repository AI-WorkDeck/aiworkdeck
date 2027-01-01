// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 凭据失败计数：先占名额，再去核对。任一时刻「失败数 + 正在核对的」不超过上限，失败满额即锁定。
 *
 * <p>名额暂时被正在核对的请求占满、而失败数还没到上限时，后来的请求等前面的出结果，不当作超限拒绝——
 * 同一办公室的人共用一个地址，同时进来的人数可以多于上限。等待用的是监视器的 wait，核对过程本身
 * （包括等官网回包）不在任何锁里。
 *
 * <p>失败按账号分开记：成功只清这个账号自己的，同一地址其他人的失败数不动。
 */
public final class FailedAttemptLimiter {

    /** 等名额最多这么久：官网单次请求的超时是 5 秒，够前面两轮都超时。 */
    private static final Duration MAX_WAIT = Duration.ofSeconds(12);
    /** 同一个键最多这么多请求排队，免得一个来源把处理线程占满。 */
    private static final int MAX_WAITING = 50;
    private static final int PURGE_THRESHOLD = 10_000;

    private final int maxFailures;
    private final long failureWindowMillis;
    private final long lockoutMillis;
    private final LongSupplier nowMillis;
    private final Map<String, State> states = new HashMap<>();
    private long lastPurgeAt = Long.MIN_VALUE;

    public FailedAttemptLimiter(int maxFailures, Duration failureWindow, Duration lockout, LongSupplier nowMillis) {
        this.maxFailures = maxFailures;
        this.failureWindowMillis = failureWindow.toMillis();
        this.lockoutMillis = lockout.toMillis();
        this.nowMillis = nowMillis;
    }

    public synchronized boolean isLocked(String key) {
        State state = states.get(key);
        return state != null && state.lockedUntil > nowMillis.getAsLong();
    }

    /** 还要锁多久；没锁是 0。 */
    public synchronized long lockedMillis(String key) {
        State state = states.get(key);
        return state == null ? 0 : Math.max(0, state.lockedUntil - nowMillis.getAsLong());
    }

    /** 测试用：有几个请求在等名额。 */
    synchronized int waiting(String key) {
        State state = states.get(key);
        return state == null ? 0 : state.waiting;
    }

    /**
     * @param account 失败记在谁名下；null 表示这个入口认不出账号，成功时只退回自己占的名额
     * @param locked  锁定期内抛什么
     * @param busy    等不到名额时抛什么
     */
    public ReservedAttempt reserve(String key, String account,
                                   Supplier<? extends RuntimeException> locked,
                                   Supplier<? extends RuntimeException> busy) {
        return reserve(key, account, Set::of, locked, busy);
    }

    /**
     * @param alsoFailed 这里的失败数之外、别处还记着刚失败过的账号：占名额和判断锁定时一并算上，
     *                   已经在失败数里的不重复算。在本类的锁里调用，不能反过来再调本类
     */
    synchronized ReservedAttempt reserve(String key, String account, Supplier<Set<String>> alsoFailed,
                                         Supplier<? extends RuntimeException> locked,
                                         Supplier<? extends RuntimeException> busy) {
        purge();
        State state = states.computeIfAbsent(key, k -> new State());
        long deadline = System.nanoTime() + MAX_WAIT.toNanos();
        while (true) {
            long now = nowMillis.getAsLong();
            if (state.lockedUntil > now) throw locked.get();
            if (now - state.lastFailureAt > failureWindowMillis) state.failures.clear();
            if (state.failed(alsoFailed.get()) + state.inFlight < maxFailures) break;
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0 || state.waiting >= MAX_WAITING) throw busy.get();
            state.waiting++;
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw busy.get();
            } finally {
                state.waiting--;
            }
        }
        state.inFlight++;
        return new ReservedAttempt(
                () -> settle(key, state, () -> fail(state, account, false, alsoFailed)),
                () -> settle(key, state, () -> fail(state, account, true, alsoFailed)),
                () -> settle(key, state, () -> { if (account != null) state.failures.remove(account); }),
                () -> settle(key, state, () -> { }));
    }

    private synchronized void settle(String key, State state, Runnable outcome) {
        state.inFlight--;
        outcome.run();
        if (state.idle() && state.failures.isEmpty() && state.lockedUntil <= nowMillis.getAsLong()) states.remove(key);
        notifyAll();
    }

    /** @param once 同一份凭据窗口里已经计过就不再计，也不延长窗口 */
    private void fail(State state, String account, boolean once, Supplier<Set<String>> alsoFailed) {
        long now = nowMillis.getAsLong();
        if (now - state.lastFailureAt > failureWindowMillis) state.failures.clear();
        if (!once || account == null || !state.failures.containsKey(account)) {
            state.failures.merge(account == null ? "" : account, 1, Integer::sum);
            state.lastFailureAt = now;
        }
        // 已经锁着就不再往后延：锁定那一刻还在核对的几份可能稍后才出结果
        if (state.lockedUntil <= now && state.failed(alsoFailed.get()) >= maxFailures) {
            state.lockedUntil = now + lockoutMillis;
            state.failures.clear(); // 锁定期满后重新给满额尝试次数
        }
    }

    private void purge() {
        long now = nowMillis.getAsLong();
        if (states.size() <= PURGE_THRESHOLD || now - lastPurgeAt < 1_000 && lastPurgeAt != Long.MIN_VALUE) return;
        lastPurgeAt = now;
        forgetExpired();
    }

    /** 窗口已过、也没锁着的全部清掉，不等同一个键再来。 */
    synchronized void forgetExpired() {
        long now = nowMillis.getAsLong();
        states.values().removeIf(s -> s.idle() && s.lockedUntil <= now && now - s.lastFailureAt > failureWindowMillis);
    }

    private static final class State {
        /** 账号 → 失败数；认不出账号的记在空串下。总数不超过上限，条目因此也不会多。 */
        final Map<String, Integer> failures = new HashMap<>();
        int inFlight;
        int waiting;
        long lastFailureAt;
        long lockedUntil;

        int failed(Set<String> alsoFailed) {
            return failures.values().stream().mapToInt(Integer::intValue).sum()
                    + (int) alsoFailed.stream().filter(account -> !failures.containsKey(account)).count();
        }

        boolean idle() {
            return inFlight == 0 && waiting == 0;
        }
    }
}
