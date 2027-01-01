// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import java.util.function.LongSupplier;

/**
 * 上次用本机账户向一台服务器换令牌没换成，什么时候才能再换。同一台服务器的所有动作共用一份：
 * 各自重试的话，一份失效的账户会在一瞬间连着被拒好几次，把同一办公室的人一起锁在外面。
 *
 * <p>只对当时那次连接有效：重新连接账户（哪怕还是同一个人）立刻可以再换。
 */
public final class SignInHold {

    static final long FIRST_WAIT_MS = 10_000;
    static final long MAX_WAIT_MS = 120_000;
    /** 服务器说的等待时间最多照等这么久，写错了也不至于再也不试。 */
    static final long MAX_SERVER_WAIT_MS = 3_600_000;

    private final LongSupplier clock;
    private AccountService.ConnectionSnapshot connection;
    private String server;
    private int failures;
    private long until;
    private boolean askedByServer;

    public SignInHold() {
        this(() -> System.nanoTime() / 1_000_000);
    }

    /** @param clock 毫秒，只增不减 */
    public SignInHold(LongSupplier clock) {
        this.clock = clock;
    }

    public synchronized boolean waiting(AccountService.ConnectionSnapshot now, String nowServer) {
        return same(now, nowServer) && clock.getAsLong() - until < 0;
    }

    /** 没换成：间隔逐次翻倍，到上限为止。 */
    public synchronized void failed(AccountService.ConnectionSnapshot now, String nowServer) {
        begin(now, nowServer);
        until = clock.getAsLong() + Math.min(FIRST_WAIT_MS << Math.min(failures - 1, 10), MAX_WAIT_MS);
        askedByServer = false;
    }

    /** 服务器说了要等多久：照它说的等。 */
    public synchronized void askedToWait(AccountService.ConnectionSnapshot now, String nowServer, long seconds) {
        begin(now, nowServer);
        until = clock.getAsLong() + Math.min(Math.max(seconds, 1) * 1000, MAX_SERVER_WAIT_MS);
        askedByServer = true;
    }

    public synchronized void succeeded() {
        connection = null;
        failures = 0;
    }

    /** 用户点了「立即检查」或系统刚唤醒：自己定的间隔不等了，服务器要求的照等。 */
    public synchronized void hurry() {
        if (!askedByServer) until = clock.getAsLong();
    }

    private void begin(AccountService.ConnectionSnapshot now, String nowServer) {
        if (!same(now, nowServer)) failures = 0;
        connection = now;
        server = nowServer;
        failures++;
    }

    private boolean same(AccountService.ConnectionSnapshot now, String nowServer) {
        return connection != null && connection.equals(now) && java.util.Objects.equals(server, nowServer);
    }
}
