// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;

import java.util.List;

/**
 * Streaming chat model with explicit cancellation handles, bounded blocking calls, consult rounds,
 * and one-shot background marking.
 */
public interface CancellableStreamingChatModel extends StreamingChatLanguageModel {

    String modelName();

    Runnable generateWithCanceller(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                   StreamingResponseHandler<AiMessage> handler);

    Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler);

    Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                          String toolChoice, StreamingResponseHandler<AiMessage> handler);

    CancellableStreamingChatModel oneShot();
}
