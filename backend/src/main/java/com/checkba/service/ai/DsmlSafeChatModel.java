// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 非流式模型的 DSML 兜底（dev-board#2224）：与流式通道 {@link OpenRouterStreamingChatModel} 同一规则——
 * 下发过的工具还原成原生调用，其余改写成文本调用，协议原文不进返回正文。插件宿主、文书解析、标题、分类等
 * 所有经 {@link ChatModelFactory} 拿非流式模型的调用方都走这一层。
 * {@code chat(ChatRequest)} 用接口默认实现（转到本类的 generate），本仓没有直接调用方。
 */
public final class DsmlSafeChatModel implements ChatLanguageModel {

    private final ChatLanguageModel delegate;

    /** 每次发送前执行，抛异常即不发（平台通道的同意闸）；没有为 null。 */
    private final Runnable beforeSend;

    private DsmlSafeChatModel(ChatLanguageModel delegate) {
        this(delegate, null);
    }

    private DsmlSafeChatModel(ChatLanguageModel delegate, Runnable beforeSend) {
        this.delegate = delegate;
        this.beforeSend = beforeSend;
    }

    /** 同一个模型，每次发送前先过 {@code gate}：长任务会一直拿着同一个实例，只在取模型时查一次不够。 */
    static ChatLanguageModel gated(ChatLanguageModel model, Runnable gate) {
        return gate == null || model == null ? model : new DsmlSafeChatModel(unwrap(model), gate);
    }

    private ChatLanguageModel ready() {
        if (beforeSend != null) beforeSend.run();
        return delegate;
    }

    public static ChatLanguageModel of(ChatLanguageModel delegate) {
        // 脚本模型（MOCK 通道）不出 DSML，且测试按实例比对它：原样返回
        if (delegate == null || delegate instanceof DsmlSafeChatModel || delegate instanceof MockChatModel) return delegate;
        return new DsmlSafeChatModel(delegate);
    }

    /** 去掉本层，拿到实际的通道模型（路由断言用：本地供应商必须真的是本地模型）。 */
    public static ChatLanguageModel unwrap(ChatLanguageModel model) {
        return model instanceof DsmlSafeChatModel d ? d.delegate : model;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return guard(ready().generate(messages), Set.of());
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        return guard(ready().generate(messages, toolSpecifications), names(toolSpecifications));
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        return guard(ready().generate(messages, toolSpecification),
                toolSpecification == null ? Set.of() : Set.of(toolSpecification.name()));
    }

    @Override
    public Set<dev.langchain4j.model.chat.Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    private static Response<AiMessage> guard(Response<AiMessage> response, Set<String> offered) {
        return response == null ? null : OpenRouterStreamingChatModel.withDsmlCalls(response, offered);
    }

    private static Set<String> names(List<ToolSpecification> specs) {
        Set<String> out = new HashSet<>();
        if (specs != null) for (ToolSpecification s : specs) out.add(s.name());
        return out;
    }
}
