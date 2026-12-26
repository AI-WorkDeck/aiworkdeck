// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 非流式模型的 DSML 兜底（dev-board#2224）：与流式通道 {@link OpenRouterStreamingChatModel} 同一规则——
 * 下发过的工具还原成原生调用，其余改写成文本调用，协议原文不进返回正文。插件宿主、文书解析、标题、分类等
 * 所有经 {@link ChatModelFactory} 拿非流式模型的调用方都走这一层。
 * {@code chat(ChatRequest)} 用接口默认实现（转到本类的 generate），本仓没有直接调用方。
 */
public final class DsmlSafeChatModel implements ChatLanguageModel {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DsmlSafeChatModel.class);

    private final ChatLanguageModel delegate;

    /** 每次发送前执行，抛异常即不发（平台通道的同意闸）；没有为 null。 */
    private final Runnable beforeSend;

    /** 失败日志里的模型名；没给就不记。 */
    private final String modelForLog;

    private DsmlSafeChatModel(ChatLanguageModel delegate, Runnable beforeSend, String modelForLog) {
        this.delegate = delegate;
        this.beforeSend = beforeSend;
        this.modelForLog = modelForLog;
    }

    /** 同一个模型，每次发送前先过 {@code gate}：长任务会一直拿着同一个实例，只在取模型时查一次不够。 */
    static ChatLanguageModel gated(ChatLanguageModel model, Runnable gate) {
        return gate == null || model == null ? model : new DsmlSafeChatModel(unwrap(model), gate,
                model instanceof DsmlSafeChatModel d ? d.modelForLog : null);
    }

    private Response<AiMessage> send(Function<ChatLanguageModel, Response<AiMessage>> call) {
        if (beforeSend != null) beforeSend.run();
        long started = System.nanoTime();
        try {
            return call.apply(delegate);
        } catch (RuntimeException e) {
            if (modelForLog != null) {
                log.warn("Background model call failed: model={} kind={} ms={} {}", modelForLog, LlmErrorClassifier.classify(e),
                        (System.nanoTime() - started) / 1_000_000L, LogSafe.why(e));
            }
            throw e;
        }
    }

    public static ChatLanguageModel of(ChatLanguageModel delegate) {
        return of(delegate, null);
    }

    public static ChatLanguageModel of(ChatLanguageModel delegate, String modelForLog) {
        // 脚本模型（MOCK 通道）不出 DSML，且测试按实例比对它：原样返回
        if (delegate == null || delegate instanceof DsmlSafeChatModel || delegate instanceof MockChatModel) return delegate;
        return new DsmlSafeChatModel(delegate, null, modelForLog);
    }

    /** 去掉本层，拿到实际的通道模型（路由断言用：本地供应商必须真的是本地模型）。 */
    public static ChatLanguageModel unwrap(ChatLanguageModel model) {
        return model instanceof DsmlSafeChatModel d ? d.delegate : model;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return guard(send(m -> m.generate(messages)), Set.of());
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        return guard(send(m -> m.generate(messages, toolSpecifications)), names(toolSpecifications));
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        return guard(send(m -> m.generate(messages, toolSpecification)),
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
