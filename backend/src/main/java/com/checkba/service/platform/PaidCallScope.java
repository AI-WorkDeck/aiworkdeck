// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.platform;

/**
 * 这一段里的付费调用只能花哪个账户的余额（dev-board#2827）：用户看过价格、点了「继续」的那个。
 *
 * <p>值是 {@link PaidServicePrices#payer()}；{@link PlatformGatewayClient} 发出请求之前拿它与当时连着的账户对一次，不同就不发。
 * null = 不限（没人在场的交办运行等）；空串 = 没有核对过账户，一律不发。跨线程要用 {@link #wrap}
 * （{@code PlatformAiUserScope.wrap} 已经带上）。
 */
public final class PaidCallScope {

    private static final ThreadLocal<String> PAYER = new ThreadLocal<>();

    private PaidCallScope() {}

    /** 要执行的那一段；它声明的异常原样抛出。 */
    @FunctionalInterface
    public interface Work<T, X extends Exception> {
        T run() throws X;
    }

    public static String payer() {
        return PAYER.get();
    }

    public static <T, X extends Exception> T call(String payer, Work<T, X> body) throws X {
        String previous = PAYER.get();
        set(payer);
        try {
            return body.run();
        } finally {
            set(previous);
        }
    }

    public static Runnable wrap(Runnable task) {
        String captured = PAYER.get();
        return () -> call(captured, () -> {
            task.run();
            return null;
        });
    }

    private static void set(String payer) {
        if (payer == null) PAYER.remove();
        else PAYER.set(payer);
    }
}
