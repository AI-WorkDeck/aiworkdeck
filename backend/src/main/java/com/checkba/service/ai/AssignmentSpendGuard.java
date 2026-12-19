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

    /** nextPromptTokens：即将发出的请求的输入 token 估计（按偏高估）；modelId：这一轮用的模型。 */
    Verdict check(String conversationId, long nextPromptTokens, String modelId);
}
