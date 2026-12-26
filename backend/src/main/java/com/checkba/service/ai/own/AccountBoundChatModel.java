// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.own.plan.PlanErrorException;
import com.checkba.service.ai.own.plan.PlanErrorReason;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A model that keeps the account it was built with. Switching to another account does not touch it, so a task
 * finishes on the account it started with; once that account is removed, signed out, or its key, address, or
 * plan login changes, the old model sends no new request. A usage-limit-only recheck is not an account change.
 */
final class AccountBoundChatModel implements CancellableStreamingChatModel {

    private final CancellableStreamingChatModel delegate;
    private final OwnAiProvider provider;
    private final OwnAiAccounts.Account account;
    private final OwnAiAccounts accounts;
    private final PlanPrograms planPrograms;
    private final PlanProvider planProvider;
    private final long planVersion;

    AccountBoundChatModel(CancellableStreamingChatModel delegate, OwnAiProvider provider,
                          OwnAiAccounts.Account account, OwnAiAccounts accounts) {
        this(delegate, provider, account, accounts, null, null, 0L);
    }

    AccountBoundChatModel(CancellableStreamingChatModel delegate, OwnAiProvider provider,
                          PlanPrograms planPrograms, PlanProvider planProvider, long planVersion) {
        this(delegate, provider, null, null, planPrograms, planProvider, planVersion);
    }

    private AccountBoundChatModel(CancellableStreamingChatModel delegate, OwnAiProvider provider,
                                  OwnAiAccounts.Account account, OwnAiAccounts accounts,
                                  PlanPrograms planPrograms, PlanProvider planProvider, long planVersion) {
        this.delegate = delegate;
        this.provider = provider;
        this.account = account;
        this.accounts = accounts;
        this.planPrograms = planPrograms;
        this.planProvider = planProvider;
        this.planVersion = planVersion;
    }

    CancellableStreamingChatModel delegate() {
        return delegate;
    }

    private Runnable send(StreamingResponseHandler<AiMessage> handler, Supplier<Runnable> request) {
        if (planProvider != null) {
            if (planPrograms == null) {
                handler.onError(new OwnAiException(provider, OwnAiException.Reason.NOT_READY));
                return () -> { };
            }
            Optional<PlanErrorReason> problem = planPrograms.unusableReason(planProvider);
            if (problem.isPresent()) {
                handler.onError(OwnAiException.fromPlanError(new PlanErrorException(planProvider, problem.get())));
                return () -> { };
            }
            if (planPrograms.providerVersion(planProvider) != planVersion) {
                handler.onError(new OwnAiException(provider, OwnAiException.Reason.OTHER));
                return () -> { };
            }
            return request.get();
        }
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
        CancellableStreamingChatModel next = delegate.oneShot();
        if (next == delegate) return this;
        return new AccountBoundChatModel(next, provider, account, accounts, planPrograms, planProvider, planVersion);
    }
}
