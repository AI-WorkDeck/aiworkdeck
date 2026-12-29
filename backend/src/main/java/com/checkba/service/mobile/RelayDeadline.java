// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import java.util.function.LongSupplier;

/**
 * 手机指令在电脑上还能不能执行（dev-board#1918）。电脑取走指令后可能马上睡着，几小时后醒来接着跑；
 * 那时手机早已按超时处理，再执行就是替用户做了一件他以为没做成的事。所以每个会改东西的动作，写之前都要 {@link #check()}。
 *
 * <p>云端随指令发剩余时长 {@code remainingMs}，不发时刻，两边的钟不必一致。电脑从<b>发出取件请求之前</b>起算，
 * 路上耽搁的时间也就算了进去。墙上时钟在睡眠时照走，但用户能改；单调时钟改不了，但有的系统上睡眠时不走。
 * 两个都看：取走得多的那个；两个差出 {@link #DRIFT_MS} 说明睡过或改过时间，中间收到过系统唤醒也一样，
 * 说不准过了多久，都按过期处理。
 */
final class RelayDeadline {

    static final long DRIFT_MS = 2_000;

    private final LongSupplier wall;
    private final LongSupplier mono;
    private final LongSupplier wakes;
    private final long wallAt;
    private final long monoAt;
    private final long wakesAt;
    private final long remainingMs;

    private RelayDeadline(LongSupplier wall, LongSupplier mono, LongSupplier wakes,
                          long wallAt, long monoAt, long wakesAt, long remainingMs) {
        this.wall = wall;
        this.mono = mono;
        this.wakes = wakes;
        this.wallAt = wallAt;
        this.monoAt = monoAt;
        this.wakesAt = wakesAt;
        this.remainingMs = remainingMs;
    }

    /**
     * 从此刻起算，先按云端等手机的 {@link MobileAssignmentRelayStore#TTL_MS} 算。
     *
     * @param wall  毫秒；mono 是纳秒；wakes 是系统唤醒过几次
     */
    static RelayDeadline startingNow(LongSupplier wall, LongSupplier mono, LongSupplier wakes) {
        return new RelayDeadline(wall, mono, wakes, wall.getAsLong(), mono.getAsLong(), wakes.getAsLong(),
                MobileAssignmentRelayStore.TTL_MS);
    }

    static RelayDeadline startingNow() {
        return startingNow(System::currentTimeMillis, System::nanoTime, () -> 0);
    }

    /** 同一个起点，换成这条指令自己的剩余时长；再长也不超过 {@link MobileAssignmentRelayStore#TTL_MS}。 */
    RelayDeadline allowing(long remainingMs) {
        return new RelayDeadline(wall, mono, wakes, wallAt, monoAt, wakesAt,
                Math.min(remainingMs, MobileAssignmentRelayStore.TTL_MS));
    }

    boolean expired() {
        long byWall = wall.getAsLong() - wallAt;
        long byMono = (mono.getAsLong() - monoAt) / 1_000_000;
        return wakes.getAsLong() != wakesAt || Math.abs(byWall - byMono) > DRIFT_MS
                || Math.max(byWall, byMono) >= remainingMs;
    }

    /** 过期就抛，调用方什么都不要写。 */
    void check() {
        if (expired()) throw MobileAssistantRelayException.expired();
    }
}
