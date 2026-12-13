// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.function.Supplier;

/**
 * dev-board#2280：辅助调用（起标题、摘要、记忆抽取、上下文压缩）替哪个会话模型干活。
 * 这些调用拿不到工具上下文，由发起方显式绑定；{@link ChatModelFactory#helperKeyModel()} 先看这里。
 * 与 {@link PlatformAiUserScope} 一样不跨线程：提交到别的线程前在新线程里重新绑定。
 */
public final class HelperModelScope {

    private static final ThreadLocal<String> KEY_MODEL = new ThreadLocal<>();

    private HelperModelScope() {
    }

    public static String current() {
        return KEY_MODEL.get();
    }

    public static <T> T call(String keyModel, Supplier<T> body) {
        String previous = KEY_MODEL.get();
        KEY_MODEL.set(keyModel);
        try {
            return body.get();
        } finally {
            if (previous == null) KEY_MODEL.remove();
            else KEY_MODEL.set(previous);
        }
    }

    public static void run(String keyModel, Runnable body) {
        call(keyModel, () -> {
            body.run();
            return null;
        });
    }
}
