// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.CancellableStreamingChatModel;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;

import java.util.List;
import java.util.function.Supplier;

/**
 * A model that keeps the account it was built with. Switching to another account does not touch it, so a task
 * finishes on the account it started with; once that account is removed or its key or address changes, the old
 * key sends no new request.
 */
final class AccountBoundChatModel implements CancellableStreamingChatModel {

    private final CancellableStreamingChatModel delegate;
    private final OwnAiProvider provider;
    private final OwnAiAccounts.Account account;
    private final OwnAiAccounts accounts;

    AccountBoundChatModel(CancellableStreamingChatModel delegate, OwnAiProvider provider,
                          OwnAiAccounts.Account account, OwnAiAccounts accounts) {
        this.delegate = delegate;
        this.provider = provider;
        this.account = account;
        this.accounts = accounts;
    }

    CancellableStreamingChatModel delegate() {
        return delegate;
    }

    private Runnable send(StreamingResponseHandler<AiMessage> handler, Supplier<Runnable> request) {
        OwnAiAccounts.Account now = accounts.find(provider.id()).orElse(null);
        if (OwnAiAccounts.sameAccount(account, now)) return request.get();
        handler.onError(new OwnAiException(provider,
                now == null ? OwnAiException.Reason.NO_KEY : OwnAiException.Reason.OTHER));
        return () -> { };
    }

    @Override
    public String modelName() {
        return delegate.modelName();
    }

    @Override
    public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
        send(handler, () -> { delegate.generate(messages, handler); return null; });
    }

    @Override
    public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                         StreamingResponseHandler<AiMessage> handler) {
        send(handler, () -> { delegate.generate(messages, tools, handler); return null; });
    }

    @Override
    public void generate(List<ChatMessage> messages, ToolSpecification tool, StreamingResponseHandler<AiMessage> handler) {
        send(handler, () -> { delegate.generate(messages, tool, handler); return null; });
    }

    @Override
    public Runnable generateWithCanceller(List<ChatMessage> messages, List<ToolSpecification> tools,
                                          StreamingResponseHandler<AiMessage> handler) {
        return send(handler, () -> delegate.generateWithCanceller(messages, tools, handler));
    }

    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> tools,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return send(handler, () -> delegate.generateForBlocking(messages, tools, maxOutputTokens, handler));
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> tools, String toolChoice,
                                 StreamingResponseHandler<AiMessage> handler) {
        return send(handler, () -> delegate.consultRound(messages, tools, toolChoice, handler));
    }

    @Override
    public CancellableStreamingChatModel oneShot() {
        delegate.oneShot();
        return this;
    }
}
