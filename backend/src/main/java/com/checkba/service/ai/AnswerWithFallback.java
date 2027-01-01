// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One request to the main answer model; the old default answers instead when that fails or comes back empty (dev-board#2990).
 * Errors another model cannot cure (consent, account, balance, a prompt too long, no network) and a 502 are thrown as they are.
 */
@Slf4j
final class AnswerWithFallback implements ChatLanguageModel {

    /** Less than this left and a second answer would not finish either. */
    static final Duration MIN_LEFT = Duration.ofSeconds(10);

    private final ChatModelFactory.PlatformChatModel first;
    private final Supplier<ChatModelFactory.PlatformChatModel> fallback;
    private final Supplier<Duration> left;
    private final BiConsumer<String, TokenUsage> unanswered;
    private final Supplier<String> second;
    private volatile Consumer<String> beforeSecond = model -> { };
    private volatile String answeredBy;
    private volatile RuntimeException firstFailure;

    AnswerWithFallback(ChatModelFactory.PlatformChatModel first, Supplier<ChatModelFactory.PlatformChatModel> fallback, Supplier<Duration> left,
                       BiConsumer<String, TokenUsage> unanswered) {
        this(first, fallback, left, unanswered, () -> null);
    }

    /** @param second names the model {@code fallback} will hand out, the same one each time */
    AnswerWithFallback(ChatModelFactory.PlatformChatModel first, Supplier<ChatModelFactory.PlatformChatModel> fallback, Supplier<Duration> left,
                       BiConsumer<String, TokenUsage> unanswered, Supplier<String> second) {
        this.first = first;
        this.fallback = fallback;
        this.left = left;
        this.unanswered = unanswered;
        this.second = second;
        this.answeredBy = first.modelId();
    }

    String answeredBy() { return answeredBy; }

    String second() { return second.get(); }

    /** Told the second model right before it is asked; when this throws, it is not asked. */
    void beforeSecond(Consumer<String> told) { beforeSecond = told; }

    /** Why the main model failed, null when it did not. */
    RuntimeException firstFailure() { return firstFailure; }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) { return ask(m -> m.generate(messages)); }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> tools) { return ask(m -> m.generate(messages, tools)); }

    private Response<AiMessage> ask(Function<ChatLanguageModel, Response<AiMessage>> call) {
        Response<AiMessage> answer = null;
        RuntimeException failure = null;
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.Kind.EMPTY_ANSWER;
        try {
            answer = call.apply(first.model());
            if (hasContent(answer)) return answer;
        } catch (RuntimeException e) {
            failure = firstFailure = e;
            kind = LlmErrorClassifier.classify(e);
        }
        // A 502 may have been answered and charged: no second model for the same question (dev-board#3198)
        if (!kind.failoverable() || LlmErrorClassifier.isMaybeProcessed(failure) || left.get().compareTo(MIN_LEFT) < 0) {
            if (failure != null) throw failure;
            return answer;
        }
        if (answer != null && answer.tokenUsage() != null) unanswered.accept(first.modelId(), answer.tokenUsage());
        ChatModelFactory.PlatformChatModel usual = fallback.get();
        if (usual == null) { // no open-weight model on offer
            if (failure != null) throw failure;
            return Response.from(AiMessage.from("")); // its tokens are recorded already
        }
        log.warn("{} {}; {} answers instead", first.modelId(), kind, usual.modelId());
        beforeSecond.accept(usual.modelId());
        answeredBy = usual.modelId();
        return call.apply(usual.model());
    }

    private static boolean hasContent(Response<AiMessage> r) {
        AiMessage m = r == null ? null : r.content();
        return m != null && (m.hasToolExecutionRequests() || m.text() != null && !m.text().isBlank());
    }
}
