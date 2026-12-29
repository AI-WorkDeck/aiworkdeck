// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.StreamingResponseHandler;

/**
 * 在 langchain4j 0.36 的 {@link StreamingResponseHandler} 之上补两条通道，给思考型模型用。
 *
 * <p>背景（dev-board#364）：OpenRouter 对 Kimi K3 这类思考型模型从第 4 秒起就在流式返回
 * {@code delta.reasoning}，同时 {@code delta.content} 恒为空串，直到思考结束才开始吐正文。
 * openai4j 0.23 的 {@code Delta} 只有 role/content/toolCalls/functionCall 四个字段，
 * reasoning 在反序列化那一刻就被丢掉；langchain4j 又只对非 null 的 content 调 {@code onNext}，
 * 于是几百秒的思考期间编排器收到的全是 {@code onNext("")}——看门狗被空 token 喂活、
 * 前端一个字节都收不到，用户分不清是死机还是在想。
 *
 * <p>两个方法都是 default 空实现：回放评测与各测试里的脚本模型仍按老接口写，不受影响。
 */
public interface ReasoningStreamingHandler extends StreamingResponseHandler<AiMessage> {

    /** 思考增量（OpenRouter 的 {@code delta.reasoning} / 各家原生的 {@code reasoning_content}）。 */
    default void onReasoning(String reasoningDelta) {
    }

    /**
     * 传输层有字节但不是内容：OpenRouter 在模型生成期间每隔几秒发一行
     * {@code : OPENROUTER PROCESSING} 注释保活。它证明「连接活着、上游还在跑」，
     * 看门狗据此刷新活动时间，不再把静默思考的模型当成死流——只在首字节之前：流开始之后
     * 供应商中途断供时保活照发，再认它停滞时限就永远到不了（dev-board#2213）。
     */
    default void onKeepAlive() {
    }

    /**
     * 原生工具调用的参数增量（{@code delta.tool_calls}）到了。它不走 {@code onNext}，但同样是模型在干活的真字节：
     * 长参数（整段文书写进工具参数）可能连续几分钟只有这种分片（dev-board#2213）。
     */
    default void onToolCallDelta() {
    }

    /**
     * 本轮的提示缓存用量（只在上游真的回了缓存字段时调一次）。
     *
     * <p>为什么不走 {@code Response.tokenUsage()}：langchain4j 0.36 的 {@code TokenUsage}
     * 只有 input/output/total 三个数，openai4j 0.23 的 {@code Usage} 也只多一个
     * {@code completion_tokens_details}——{@code prompt_tokens_details.cached_tokens}
     * 在反序列化那一刻就被丢掉了，只能从原始 JSON 里读。
     *
     * <p>为什么挂在 handler 上而不在通道里直接打日志：模型实例按
     * (key, baseUrl, modelId) 缓存、跨会话共享，拿不到 conversationId；
     * 而 {@code AgentStreamHandler} 每轮新建，会话 id 就在它手里。
     *
     * @param promptTokens     本轮输入 token 总数
     * @param cachedTokens     其中从缓存读到的（按缓存读价计，约为输入价的 1/10）
     * @param cacheWriteTokens 本轮写入缓存的（5 分钟 TTL 按输入价 1.25x 计）
     */
    default void onCacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
    }

    /**
     * OpenRouter 在最后一个流事件 {@code usage.cost} 里回报的本次调用实扣（美元，厂商口径；dev-board#2512）。
     * 只在直连 OpenRouter 的通道、值为有限非负数时回调；与 {@link #onCacheUsage} 同在最后一块，先于 onComplete。
     */
    default void onProviderCost(java.math.BigDecimal costUsd) {
    }

    /**
     * 通道要换家重发同一次请求之前问一声（复审 17 F17-1）：交办运行里重发也要先过花费闸。false = 不重发（照原流程报错或等待）。
     */
    default boolean mayResend() {
        return true;
    }

    /**
     * 本轮实际承接请求的上游供应商（OpenRouter 在每个流式分片顶层带 {@code "provider"}，
     * 如 {@code "Moonshot AI"}）。每轮至多回调一次，且在该分片的内容回调之前。
     *
     * <p>只用于诊断日志（dev-board#1061：同一个模型今早 4 秒出首字、下午 41 秒，
     * 差别在 OpenRouter 路由到了哪一家）。不进埋点、不落库。
     */
    default void onProvider(String provider) {
    }

    /**
     * Q24：本轮的计费标记（32 位小写十六进制），平台通道请求据此带 {@code X-AWD-Turn}。
     * 只有用户对话轮次（主循环与其子任务）返回非空；其余调用不带，费用照常记在账上，只是不归入某一轮。
     */
    default String turnTag() {
        return null;
    }

    /**
     * Random id of the conversation or subtask this request belongs to; keeps its requests on the host that holds their
     * prompt cache ({@link PromptCacheSessions}). Null: not sent.
     */
    default String promptSession() {
        return null;
    }

    /** How many messages from the start the next request will send again unchanged; prompt cache markers go only there. */
    default int lastingMessages() {
        return Integer.MAX_VALUE;
    }

    /**
     * 通道交给 handler 的「换家重发」动作（dev-board#1061）：首字节前只收到保活超过
     * {@code afterSeconds} 秒时，handler 的看门狗调用 {@code requeue}。它掐掉本次请求、
     * 带 {@code provider.ignore} 重发<b>一次</b>；返回 false 表示没有重发（已用过/已到终态/已取消）。
     * 只有配置了供应商路由的通道会调用本方法。
     */
    default void bindProviderRequeue(int afterSeconds, java.util.function.BooleanSupplier requeue) {
    }

    /**
     * 通道交给 handler 的「出字后停滞换家」动作（dev-board#2233）：首字之后流停滞到看门狗时限、
     * 且本轮正文一个非空白字都没出过时，看门狗调用它。它掐掉本次请求、带 {@code provider.ignore=[停滞那家]}
     * 重发<b>一次</b>；返回 false 表示没有重发（已用过/不知道是哪家/已到终态/已取消）。
     * 只有经 OpenRouter 且非平台账户 Key 的通道会调用本方法。
     */
    default void bindStallRequeue(java.util.function.BooleanSupplier requeue) {
    }
}
