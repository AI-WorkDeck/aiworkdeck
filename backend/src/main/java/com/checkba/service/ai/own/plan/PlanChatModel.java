// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.CancellableStreamingChatModel;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Shared {@link CancellableStreamingChatModel} implementation for both {@code chatgpt-plan}
 * (Codex app-server) and {@code claude-plan} (Claude Code CLI).
 *
 * <p>Delegates session lifecycle, MCP tool-result bridging, history replay, image encoding, and
 * {@link #release(String)} to {@link PlanConversationManager}.
 */
public final class PlanChatModel implements CancellableStreamingChatModel {

    private final PlanProvider provider;
    private final String modelName;
    private final PlanConversationManager manager;
    private final boolean oneShot;
    private final Supplier<PlanConversationManager.ConversationScope> scopeSupplier;

    public PlanChatModel(PlanProvider provider, String modelName, PlanConversationManager manager) {
        this(provider, modelName, manager, false, null);
    }

    PlanChatModel(PlanProvider provider, String modelName, PlanConversationManager manager,
                  boolean oneShot, Supplier<PlanConversationManager.ConversationScope> scopeSupplier) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.modelName = modelName == null ? "" : modelName.trim();
        this.manager = Objects.requireNonNull(manager, "manager");
        this.oneShot = oneShot;
        this.scopeSupplier = scopeSupplier;
    }

    public PlanProvider provider() {
        return provider;
    }

    @Override
    public String modelName() {
        return modelName;
    }

    @Override
    public PlanChatModel oneShot() {
        return new PlanChatModel(provider, modelName, manager, true, scopeSupplier);
    }

    /**
     * Releases any live CLI thread/process and revokes the MCP token bound to
     * {@code (userId, conversationId)} without affecting other users.
     */
    public void release(Long userId, String conversationId) {
        manager.release(userId, conversationId);
    }

    @Override
    public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, null, handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, ToolSpecification toolSpecification,
                         StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, toolSpecification == null ? null : List.of(toolSpecification), handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                         StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, toolSpecifications, handler);
    }

    @Override
    public Runnable generateWithCanceller(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                          StreamingResponseHandler<AiMessage> handler) {
        return manager.startRound(provider, modelName, oneShot, scopeSupplier, messages, toolSpecifications, handler);
    }

    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        // Blocking/background helper calls always run in an isolated ephemeral one-shot session.
        return manager.startRound(provider, modelName, true, scopeSupplier, messages, toolSpecifications, handler);
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        List<ToolSpecification> effectiveTools = "none".equals(toolChoice) ? List.of() : toolSpecifications;
        return manager.startRound(provider, modelName, oneShot, scopeSupplier, messages, effectiveTools, handler);
    }
}
