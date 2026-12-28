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

    /** 没有跨境同意、交办指定的模型又可能离开内地：这次要改用的模型；不用换返回 null（dev-board#2650）。 */
    default com.checkba.service.ai.PlatformModelCatalog.Model replacedModel(AssistantAssignment assignment) { return null; }

    /**
     * 新开一个 assignment 范围的隐藏对话，只签发、还不提交。引擎先把会话 id 落到运行行上再 {@link #start}：
     * 提交之后应用退出，重启时也知道这次可能已经计费（成本按「结算中」处理，不当成没花钱）。
     */
    String issue(AssistantAssignmentRun run, AssistantAssignment assignment);

    /** 这一轮会不会走平台（AWD 账户）通道：开跑前记到运行行上，结算时据此不把它判成「不计费」。 */
    boolean platformChannel();

    /** 把 prompt 交给编排器，在 {@link #issue} 签发的会话里跑。 */
    Started start(AssistantAssignmentRun run, AssistantAssignment assignment, String prompt, String conversationId);

    Poll poll(AssistantAssignmentRun run);

    /** 超时：停掉这一轮。 */
    void cancel(AssistantAssignmentRun run);

    /**
     * 这次运行有没有真正发出过模型请求（走查 B2）：FALSE = 确定一次都没发（不可能计费）；TRUE = 发过；
     * null = 不知道（例如应用重启过，会话不是这个进程跑的）。只有 FALSE 能让失败的运行直接记为不计费。
     */
    default Boolean modelRequestsSent(AssistantAssignmentRun run) {
        return null;
    }

    /** 这次运行真正读到 / 没读到的文件（读取工具执行时记下的）；不知道（没记、应用重启过）返回 null。 */
    default com.checkba.service.ai.FileReadLedger.Reads fileReads(AssistantAssignmentRun run) {
        return null;
    }

    /** 给过这次运行的材料里写着的数（dev-board#2810）；没有账（应用重启过）返回 null。 */
    default java.util.NavigableSet<java.math.BigDecimal> givenAmounts(AssistantAssignmentRun run) {
        return null;
    }

    /** 给过这次运行的材料里写着的法条与利率（dev-board#2969）；没有账（应用重启过）返回 null，那时不提醒。 */
    default com.checkba.service.ai.LegalSourceCheck.Basis legalSources(AssistantAssignmentRun run) {
        return null;
    }

    /** 这次运行到了单次花费上限、没读完全部文件（第一级花费闸）。 */
    default boolean stoppedReadingAtLimit(AssistantAssignmentRun run) {
        return false;
    }

    /** 没读完的原因（{@code AssignmentTexts.STOPPED_*}）；读完了返回 null。 */
    default String stoppedReadingReason(AssistantAssignmentRun run) {
        return stoppedReadingAtLimit(run) ? AssignmentTexts.STOPPED_SPEND : null;
    }

    /** 运行中途换到备用模型时，写出结果的模型的显示名；没换过返回 null。 */
    default String answeredModel(AssistantAssignmentRun run) {
        return null;
    }

    /** 运行行已经收尾：放掉为这条会话记的东西。 */
    default void release(AssistantAssignmentRun run) {
    }
}
