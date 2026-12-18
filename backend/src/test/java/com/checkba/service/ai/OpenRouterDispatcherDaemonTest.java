// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 模型请求的分发线程是守护线程（复审 S1-A）：退出前一分钟内的模型调用不再拖住进程。 */
class OpenRouterDispatcherDaemonTest {

    @Test
    void theSharedModelClientDispatchesOnDaemonThreads() throws Exception {
        boolean daemon = OpenRouterStreamingChatModel.sharedDispatcherExecutor()
                .submit(() -> Thread.currentThread().isDaemon()).get(5, TimeUnit.SECONDS);
        assertTrue(daemon, "OkHttp's default dispatcher threads are non-daemon and live 60 s");
    }
}
