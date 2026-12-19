// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

/**
 * 交办运行中途的花费闸（dev-board#2509）：编排器在交办运行每一轮发请求之前问一次。
 * 实现在交办模块（{@code AssignmentRunSpendGuard}），编排器只认这个接口。
 */
public interface AssignmentSpendGuard {

    enum Verdict {
        /** 照常。 */
        GO,
        /** 第一级：这次运行到了单次花费上限——不再读文件，用已读到的内容写完。 */
        STOP_READING,
        /** 第二级：月上限（本月已花 + 这次已花，或加上即将发出的这一次请求）到了——不再发请求。 */
        STOP
    }

    /** 主模型一轮的输出预留（token）：按输出价计进「下一次请求」，宁可估高（复审 17 R17-2 C）。 */
    long OUTPUT_ALLOWANCE_TOKENS = 8_000;

    /** nextPromptTokens：即将发出的请求的输入 token 估计（按偏高估）；modelId：这一轮用的模型。输出按 {@link #OUTPUT_ALLOWANCE_TOKENS} 计。 */
    default Verdict check(String conversationId, long nextPromptTokens, String modelId) {
        return check(conversationId, nextPromptTokens, OUTPUT_ALLOWANCE_TOKENS, modelId);
    }

    /** 同上，指定输出预留（逐份核查的一包用较小的预留）。 */
    Verdict check(String conversationId, long nextPromptTokens, long nextOutputTokens, String modelId);

    /**
     * reserveDraft：这一轮之后还要留出一轮写稿（复审 17 跟进 G3）。为真时第一级按「已花 + 这一轮 + 同样大的一轮写稿」判，
     * 到了就让这一轮直接写稿；第二级不变。默认（测试替身）忽略这个参数。
     */
    default Verdict check(String conversationId, long nextPromptTokens, long nextOutputTokens, String modelId, boolean reserveDraft) {
        return check(conversationId, nextPromptTokens, nextOutputTokens, modelId);
    }

    /**
     * 一段文字大约多少 token，往高里估（复审 17 R17-2 C）：非 ASCII 字符每个 1.5（中文在一些分词器上到 1.3–1.7），
     * ASCII 每 4 个算 1 个。
     */
    static long estimateTokens(CharSequence text) {
        if (text == null) return 0;
        long ascii = 0, other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) ascii++; else other++;
        }
        return (other * 3 + 1) / 2 + (ascii + 3) / 4;
    }
}
