// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Sends a background request again after a failure that says nothing was answered (dev-board#3198). langchain4j's own
 * retry repeats every failure, a 502 included, and a 502 may already have been answered and charged. The wrapped model
 * is therefore built with {@code maxRetries(0)} and this class decides: no connection, a timeout, 429 and 5xx other
 * than 502 are tried again, everything else is reported at once.
 */
public final class RetryingChatModel implements ChatLanguageModel {

    /** What langchain4j did by default: three requests in all. */
    public static final int ATTEMPTS = 3;
    private static final long DELAY_MILLIS = 500;
    /** A rate limit needs longer to clear than a dropped connection. */
    private static final long RATE_LIMIT_DELAY_MILLIS = 1_500;
    private static final Logger log = LoggerFactory.getLogger(RetryingChatModel.class);

    private final ChatLanguageModel delegate;

    public RetryingChatModel(ChatLanguageModel delegate) {
        this.delegate = delegate;
    }

    ChatLanguageModel delegate() {
        return delegate;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return send(() -> delegate.generate(messages));
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        return send(() -> delegate.generate(messages, toolSpecifications));
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        return send(() -> delegate.generate(messages, toolSpecification));
    }

    private static <T> T send(Supplier<T> call) {
        return send(call, ATTEMPTS, e -> isTransient(e)
                || LlmErrorClassifier.classify(e) == LlmErrorClassifier.Kind.RATE_LIMITED);
    }

    /** 断线、超时、5xx 才重试；4xx（额度、零留存拒绝）重发也不会好。502 可能已经处理并计费，不重发（dev-board#3198）。 */
    static boolean isTransient(RuntimeException e) {
        if (LlmErrorClassifier.isMaybeProcessed(e)) return false;
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(e);
        return kind == LlmErrorClassifier.Kind.TRANSIENT || kind == LlmErrorClassifier.Kind.NETWORK_UNREACHABLE;
    }

    static <T> T send(Supplier<T> call, int maxAttempts, Predicate<RuntimeException> retryable) {
        for (int attempt = 1; ; attempt++) {
            try {
                return call.get();
            } catch (RuntimeException e) {
                if (attempt >= maxAttempts || Thread.currentThread().isInterrupted() || !retryable.test(e)) throw e;
                LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(e);
                log.warn("Background AI call failed ({}), attempt {}/{}; retrying", kind, attempt, maxAttempts);
                try {
                    Thread.sleep((kind == LlmErrorClassifier.Kind.RATE_LIMITED ? RATE_LIMIT_DELAY_MILLIS : DELAY_MILLIS) * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
