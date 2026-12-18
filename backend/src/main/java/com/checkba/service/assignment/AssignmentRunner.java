// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;

/**
 * 引擎与编排器之间的接缝：交一轮、问这一轮结束没有、说了什么。引擎的单测用假实现。
 * 生产实现是 {@link OrchestratorAssignmentRunner}。
 */
interface AssignmentRunner {

    record Started(String conversationId, String agentRunId) {}

    enum State { RUNNING, FINISHED, FAILED, NEEDS_INPUT }

    /** text：FINISHED 时是最终回答（已去掉执行日志）；FAILED 时是落库的失败提示；NEEDS_INPUT 时是助手的问题。 */
    record Poll(State state, String code, String text) {
        static Poll running() { return new Poll(State.RUNNING, null, null); }
        static Poll finished(String text) { return new Poll(State.FINISHED, null, text); }
        static Poll failed(String code, String message) { return new Poll(State.FAILED, code, message); }
        static Poll needsInput(String question) { return new Poll(State.NEEDS_INPUT, null, question); }
    }

    /** 付费通道的同步预检；不过时抛 {@code AccountException}。 */
    void ensurePaidAccess(Long userId);

    /** 新开一个 assignment 范围的隐藏对话，把 prompt 交给编排器。 */
    Started start(AssistantAssignmentRun run, AssistantAssignment assignment, String prompt);

    Poll poll(AssistantAssignmentRun run);

    /** 超时：停掉这一轮。 */
    void cancel(AssistantAssignmentRun run);
}
