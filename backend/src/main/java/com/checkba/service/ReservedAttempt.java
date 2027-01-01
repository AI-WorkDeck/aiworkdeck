// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

/**
 * 动手之前先占下的一个名额。几种了结方式只有第一个生效，之后的调用都是空操作：
 * {@link #keep()} 这次计数（凭据不对、验证码已发出）；{@link #keepOnce()} 同上，但同一份凭据只计一次；{@link #succeed()} 凭据正确，退回自己占的，
 * 并清掉同一账号自己的失败数；{@link #close()} 没有结果（网络故障、业务拒绝），只退回自己占的。
 * 放进 try-with-resources 或 finally，异常路径上名额也不会漏还。
 */
public final class ReservedAttempt implements AutoCloseable {

    /** 不限次时用（local-mode）。 */
    static final ReservedAttempt UNLIMITED = new ReservedAttempt(() -> { }, () -> { }, () -> { });

    private final Runnable keep;
    private final Runnable keepOnce;
    private final Runnable succeed;
    private final Runnable release;
    private final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean();

    ReservedAttempt(Runnable keep, Runnable succeed, Runnable release) {
        this(keep, keep, succeed, release);
    }

    ReservedAttempt(Runnable keep, Runnable keepOnce, Runnable succeed, Runnable release) {
        this.keep = keep;
        this.keepOnce = keepOnce;
        this.succeed = succeed;
        this.release = release;
    }

    public void keep() {
        settle(keep);
    }

    public void keepOnce() {
        settle(keepOnce);
    }

    public void succeed() {
        settle(succeed);
    }

    @Override
    public void close() {
        settle(release);
    }

    private void settle(Runnable how) {
        if (this != UNLIMITED && settled.compareAndSet(false, true)) how.run();
    }
}
