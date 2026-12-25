// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.function.Supplier;

/**
 * 云端还没有地方征求跨境同意的功能（手机采集整理、手机助理、会话助理、客户问答助手，dev-board#2650）：
 * 在 {@code ai.user-consent.check=asking} 时不拦。必须在入口明写；没写的一律要同意，不从「缺了什么上下文」推断。
 * 只在当前线程有效，模型要在里面取。桌面端与手机端都能征求后，把开关改成 {@code all}，本类随之失效。
 */
public final class ConsentExemption {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

    private ConsentExemption() {}

    static boolean active() {
        return ACTIVE.get() != null;
    }

    public static <T> T call(Supplier<T> body) {
        Boolean previous = ACTIVE.get();
        ACTIVE.set(Boolean.TRUE);
        try {
            return body.get();
        } finally {
            if (previous == null) ACTIVE.remove();
        }
    }
}
