// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.SseEmitterService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.DefaultLifecycleProcessor;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 服务器停机时先答完手上的请求再退出（dev-board#3198）。只在带 ops 配置的服务器上打开；
 * 桌面自带的后端没有这个 bean，退出时照旧立即收掉长连接（dev-board#2103）。
 *
 * <p>与 Web 服务器的优雅停机同一阶段：普通请求由 Tomcat 等，这里等正在回答的 AI 轮次。没有在回答的
 * 对话连接在 ContextClosedEvent 当场关掉；一轮答完就关它的连接；到上限仍没答完的一并关掉，运行记录留在
 * RUNNING，下次启动由 AgentRunRecoveryService 记为中断，用户看到「继续」。
 *
 * <p>上限按阶段各算各的：监听端口当场关，本阶段最多 answer-within（20 秒）；之后定时任务最多等
 * timeout-per-shutdown-phase（5 秒），审计、知识库收尾再各等最多 5 秒。都占满时合计约 35 秒，改任何一段都要重新实测总时长。
 */
@Slf4j
@Component
@ConditionalOnProperty("awd.shutdown.finish-requests")
public class FinishRequestsOnShutdown implements SmartLifecycle {

    /** 比阶段上限早一点收流，让 Tomcat 在本阶段内就看到请求结束。 */
    private static final long CLOSE_AHEAD_MS = 1000;
    private static final long POLL_MS = 100;

    private final AgentOrchestrator orchestrator;
    private final AgentRunStateService runStates;
    private final SseEmitterService streams;
    private final long answerWithinMs;
    private volatile boolean running;

    public FinishRequestsOnShutdown(AgentOrchestrator orchestrator, AgentRunStateService runStates,
                                    SseEmitterService streams, DefaultLifecycleProcessor lifecycle,
                                    @Value("${awd.shutdown.answer-within:20s}") Duration answerWithin) {
        this.orchestrator = orchestrator;
        this.runStates = runStates;
        this.streams = streams;
        this.answerWithinMs = answerWithin.toMillis();
        lifecycle.setTimeoutForShutdownPhase(getPhase(), answerWithinMs);
        streams.keepOpenOnShutdownWhile(orchestrator::hasActiveRun);
    }

    @Override public int getPhase() { return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE; }
    @Override public void start() { running = true; }
    @Override public void stop() { running = false; }
    @Override public boolean isRunning() { return running; }

    @Override
    public void stop(Runnable callback) {
        Thread waiter = new Thread(() -> {
            try {
                awaitAnswers();
            } finally {
                running = false;
                callback.run();
            }
        }, "finish-requests");
        waiter.setDaemon(true);
        waiter.start();
    }

    private void awaitAnswers() {
        long deadline = System.nanoTime() + Duration.ofMillis(Math.max(0, answerWithinMs - CLOSE_AHEAD_MS)).toNanos();
        try {
            while (orchestrator.activeRunCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(POLL_MS);
                streams.closeFinished();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int unfinished = orchestrator.activeRunCount();
        if (unfinished > 0) {
            log.warn("Shutting down with {} AI answer(s) unfinished; they can be resumed after the restart", unfinished);
            runStates.leaveUnfinishedForRecovery();
        }
        streams.closeAll();
    }
}
