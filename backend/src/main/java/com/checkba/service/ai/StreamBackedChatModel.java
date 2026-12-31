// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 非流式调用（起标题、摘要、记忆、文档解析等后台辅助调用）走自有的 {@link OpenRouterStreamingChatModel}，
 * 收齐再返回。只给带隐私路由（零留存 / 优先供应商）的模型用：langchain4j 0.36 的 {@code OpenAiChatModel}
 * 没法往请求体加 {@code provider} 字段。计费标记照旧：流式通道按 {@code PlatformTurnScope} 记生成 id。
 */
public final class StreamBackedChatModel implements ChatLanguageModel {

    /** 传输层 callTimeout 已是墙钟上限；这里多等一点，让传输层先报出真实错误。 */
    private static final long GRACE_MILLIS = 2_000;
    /** 与 langchain4j RetryUtils 的默认口径相近（500ms 起、逐次变长）。 */
    private static final long RETRY_DELAY_MILLIS = 500;
    private static final Logger log = LoggerFactory.getLogger(StreamBackedChatModel.class);

    private final CancellableStreamingChatModel delegate;
    private final Duration timeout;
    private final Integer maxOutputTokens;
    private final int maxAttempts;

    /** 只发一次：限时调用与平台通道（0.94.3 起就是 maxRetries(0)，调用方自己管重试或不许重放）。 */
    public StreamBackedChatModel(CancellableStreamingChatModel delegate, Duration timeout, Integer maxOutputTokens) {
        this(delegate, timeout, maxOutputTokens, 1);
    }

    /** @param maxAttempts 连同首次在内最多发几次（dev-board#2319）；重发的是同一个请求体，零留存限制原样带着 */
    public StreamBackedChatModel(CancellableStreamingChatModel delegate, Duration timeout, Integer maxOutputTokens,
                                 int maxAttempts) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.delegate = delegate.oneShot();
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.maxOutputTokens = maxOutputTokens;
    }

    OpenRouterStreamingChatModel delegate() {
        return delegate instanceof OpenRouterStreamingChatModel or ? or : null;
    }

    public CancellableStreamingChatModel streamingDelegate() {
        return delegate;
    }

    int maxAttempts() {
        return maxAttempts;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return generate(messages, (List<ToolSpecification>) null);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        // 与流式模型同一语义：单工具退化成「只提供这一个工具」
        return generate(messages, toolSpecification == null ? null : List.of(toolSpecification));
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        for (int attempt = 1; ; attempt++) {
            try {
                return generateOnce(messages, toolSpecifications);
            } catch (RuntimeException e) {
                if (attempt >= maxAttempts || Thread.currentThread().isInterrupted() || !isRetryable(e)) throw e;
                log.warn("Background AI call failed ({}), attempt {}/{}; retrying",
                        LlmErrorClassifier.classify(e), attempt, maxAttempts);
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** 断线、超时、5xx 才重试；4xx（含限流、额度）与零留存拒绝重发也不会好。502 可能已经处理并计费，不重发（dev-board#3198）。 */
    private static boolean isRetryable(RuntimeException e) {
        if (LlmErrorClassifier.isMaybeProcessed(e)) return false;
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(e);
        return kind == LlmErrorClassifier.Kind.TRANSIENT || kind == LlmErrorClassifier.Kind.NETWORK_UNREACHABLE;
    }

    private Response<AiMessage> generateOnce(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        Runnable cancel = delegate.generateForBlocking(messages, toolSpecifications, maxOutputTokens,
                new StreamingResponseHandler<>() {
                    @Override public void onNext(String token) { }
                    @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
                    @Override public void onError(Throwable error) { done.completeExceptionally(error); }
                });
        try {
            return done.get(timeout.toMillis() + GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            cancel.run();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI request interrupted", e);
        } catch (TimeoutException e) {
            cancel.run();
            throw new IllegalStateException("AI request timed out after " + timeout.toSeconds() + "s", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // 空回复：OpenAiChatModel 给的是空文本，不是异常——保持调用方看到的形态
            if (cause instanceof OpenRouterStreamingChatModel.EmptyResponseException empty) {
                return Response.from(AiMessage.from(""), empty.tokenUsage());
            }
            if (cause instanceof RuntimeException re) throw re;
            throw new IllegalStateException(cause == null ? "AI request failed" : cause.getMessage(), cause);
        }
    }
}
