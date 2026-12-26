// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.tools.AssignmentTools;
import com.checkba.service.assistant.AssignmentTargets;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 交办确认卡的确认 / 取消（dev-board#2509 Round-2 P0）：零 LLM 调用、双击幂等。
 * 桌面的确认卡接口与手机中转（dev-board#2588）用这一份。除 assignments 外都可为 null。
 */
public record AssignmentConfirmCard(AssignmentService assignments, AgentInboxService inbox, ProjectAiMessageService messages,
                                    AgentRunStateService runStates, SseEmitterService sse, AssignmentTargets targets) {

    public static final String ALREADY_HANDLED = "ALREADY_HANDLED";

    /** projectId：对话所在的项目；modelId：只在卡上没写模型（升级前出的卡）时用。返回 {status: CONFIRMED | CANCELLED | ALREADY_HANDLED, assignment, reply, decisionLabel?}。 */
    public Map<String, Object> decide(Long userId, Long projectId, String conversationId, String questionId,
                                      boolean confirm, String modelId) {
        assignments.requireProject(projectId, userId);
        if (inbox == null) {
            throw new IllegalStateException(LangText.of("确认服务未就绪", "Confirmation service is unavailable"));
        }
        if (!confirm) {
            AgentInboxService.PendingCall pending = inbox.takePendingCallByQuestionId(
                    conversationId, projectId, userId, questionId, AssignmentConfirmation.TOOL);
            if (pending == null) return view(ALREADY_HANDLED, null, null);
            String reply = AssignmentTools.cancellationSentence();
            finish(userId, projectId, conversationId, reply);
            Map<String, Object> out = view("CANCELLED", null, reply);
            out.put("decisionLabel", LangText.of("取消", "Cancel"));
            return out;
        }
        // 与工具执行同一份判定（dev-board#2588）：助理对话里建到 matterId 那个案件、归这个助理
        AssignmentTargets.Target[] target = {null};
        AssistantAssignment created = inbox.consumePendingCallByQuestionId(
                conversationId, projectId, userId, questionId, AssignmentConfirmation.TOOL,
                pending -> {
                    AssignmentDraft draft = AssignmentDraft.fromArgsJson(pending.argsJson()).validate();
                    String model = pending.modelIdOr(modelId);
                    target[0] = targets == null ? null : targets.resolve(pending.argsJson(), projectId, userId);
                    if (target[0] == null || !target[0].fromAssistant() && target[0].problem() == null) {
                        return assignments.create(draft, projectId, userId, conversationId, model, LangText.localeCode());
                    }
                    if (target[0].problem() != null) throw new IllegalArgumentException(target[0].problem());
                    return assignments.create(draft, target[0].projectId(), userId, conversationId, model,
                            LangText.localeCode(), target[0].assistantId());
                });
        if (created == null) return view(ALREADY_HANDLED, null, null);
        String reply = AssignmentTools.confirmationSentence(created, target[0]);
        finish(userId, projectId, conversationId, reply);
        if (sse != null) {
            sse.send(conversationId, "client_action",
                    "{\"action\":\"assignment_changed\",\"projectId\":"
                            + (target[0] == null ? projectId : target[0].projectId()) + "}");
        }
        Map<String, Object> out = view("CONFIRMED", assignments.assignmentView(created), reply);
        out.put("decisionLabel", LangText.of("确认", "Confirm"));
        return out;
    }

    private void finish(Long userId, Long projectId, String conversationId, String reply) {
        if (messages != null) messages.saveMessage(String.valueOf(projectId), userId, conversationId, "ASSISTANT", reply);
        if (runStates != null) runStates.mark(conversationId, AgentRunStateService.RunStatus.FINISHED, projectId, userId);
    }

    private static Map<String, Object> view(String status, Map<String, Object> assignment, String reply) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("assignment", assignment);
        out.put("reply", reply);
        return out;
    }
}
