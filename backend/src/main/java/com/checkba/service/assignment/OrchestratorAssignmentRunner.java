// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.model.entity.AgentRunRecord;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AiFailureNotices;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ConversationIssuanceService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 照 {@code PluginAgentSessionService.submit} 的路子把一次交办运行交给现有编排器：
 * 新开 assignment 范围的隐藏对话 → inbox → acceptInboxSubmission。模式 ASK（只读工具）、
 * clientCapability=none，所以模型路由、零留存、额度门、文件可见范围与律师手动发起的一轮相同。
 * 「结束没有、说了什么」读运行状态与落库的消息，不读 SSE。
 */
@Component
class OrchestratorAssignmentRunner implements AssignmentRunner {

    private static final Pattern QUESTION_TAG = Pattern.compile("(?is)<question\\b[^>]*>(.*?)</question>");
    private static final Pattern QUESTION_ARG = Pattern.compile("\"question\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private final ConversationIssuanceService issuance;
    private final ProjectAiMessageService messages;
    private final AgentInboxService inbox;
    private final AgentOrchestrator orchestrator;
    private final AgentRunStateService runStates;
    private final AgentRunRecordRepository runRecords;
    private final ChatModelFactory models;

    OrchestratorAssignmentRunner(ConversationIssuanceService issuance, ProjectAiMessageService messages,
                                 AgentInboxService inbox, AgentOrchestrator orchestrator,
                                 AgentRunStateService runStates, AgentRunRecordRepository runRecords,
                                 ChatModelFactory models) {
        this.issuance = issuance;
        this.messages = messages;
        this.inbox = inbox;
        this.orchestrator = orchestrator;
        this.runStates = runStates;
        this.runRecords = runRecords;
        this.models = models;
    }

    @Override
    public void ensurePaidAccess(Long userId) {
        models.ensurePaidAccess(userId);
    }

    @Override
    public com.checkba.service.ai.PlatformModelCatalog.Model replacedModel(AssistantAssignment assignment) {
        return models.unattendedReplacement(assignment.getUserId(), assignment.getModelId());
    }

    @Override
    public boolean platformChannel() {
        try {
            return models.resolveProvider() == com.checkba.config.AiModelProperties.Provider.AWD_CLOUD;
        } catch (RuntimeException unknown) {
            return true;   // 读不出就按平台算：宁可算不出，也不把要计费的当成不计费
        }
    }

    @Override
    public String issue(AssistantAssignmentRun run, AssistantAssignment assignment) {
        String conversation = issuance.issue(run.getUserId(), run.getProjectId(), ConversationIssuanceService.ASSIGNMENT_SCOPE);
        orchestrator.noteAssignmentConversationStarted(conversation);
        return conversation;
    }

    @Override
    public Boolean modelRequestsSent(AssistantAssignmentRun run) {
        Integer sent = orchestrator.assignmentModelRequestsSent(run.getConversationId());
        return sent == null ? null : sent > 0;
    }

    @Override
    public boolean stoppedReadingAtLimit(AssistantAssignmentRun run) {
        return stoppedReadingReason(run) != null;
    }

    @Override
    public String stoppedReadingReason(AssistantAssignmentRun run) {
        // 编排器收起了读取（单次花费上限 / 步数上限），或逐份核查因花费停在半路（G4）。逐份核查停下的说核查，
        // 步数上限的说步数（各说各的，不都推给花费）
        String orchestrated = orchestrator.assignmentStoppedReadingReason(run.getConversationId());
        if (com.checkba.service.ai.AgentOrchestrator.STOPPED_READING_ROUNDS.equals(orchestrated)) return AssignmentTexts.STOPPED_ROUNDS;
        if (com.checkba.service.ai.FileReadLedger.stopped(run.getConversationId())) return AssignmentTexts.STOPPED_REVIEW;
        return orchestrated == null ? null : AssignmentTexts.STOPPED_SPEND;
    }

    @Override
    public String answeredModel(AssistantAssignmentRun run) {
        ProjectAiMessage last = lastAssistant(run.getConversationId());   // 落在消息行上，应用重启后也读得到
        return last == null ? null : last.getAnsweredModel();
    }

    @Override
    public java.util.NavigableSet<java.math.BigDecimal> givenAmounts(AssistantAssignmentRun run) {
        return com.checkba.service.ai.FileReadLedger.given(run.getConversationId());
    }

    @Override
    public com.checkba.service.ai.LegalSourceCheck.Basis legalSources(AssistantAssignmentRun run) {
        return com.checkba.service.ai.FileReadLedger.legal(run.getConversationId());
    }

    @Override
    public com.checkba.service.ai.FileReadLedger.Reads fileReads(AssistantAssignmentRun run) {
        return com.checkba.service.ai.FileReadLedger.of(run.getConversationId());
    }

    @Override
    public void release(AssistantAssignmentRun run) {
        com.checkba.service.ai.FileReadLedger.forget(run.getConversationId());
        orchestrator.forgetAssignmentConversation(run.getConversationId());
    }

    @Override
    public Started start(AssistantAssignmentRun run, AssistantAssignment assignment, String prompt, String conversation) {
        AgentChatRequest request = new AgentChatRequest();
        request.setProjectId(run.getProjectId());
        request.setConversationId(conversation);
        request.setMessage(prompt);
        request.setClientRequestId("assignment-run-" + run.getId());
        request.setSubmissionMode(AgentInboxService.QUEUE);
        request.setMode("ASK");
        request.setClientCapability("none");
        // 换了模型就直接提交换好的那个：结果里说用了哪个，实际就是哪个
        request.setModel(run.getReplacedModelId() != null ? run.getReplacedModelId() : assignment.getModelId());
        request.setAppLanguage(assignment.getAppLanguage());
        var item = inbox.submit(request, run.getUserId());
        if (AgentInboxService.DELETED.equals(item.getState())) {
            throw new IllegalStateException("assignment run submission was withdrawn");
        }
        String agentRunId = orchestrator.acceptInboxSubmission(item.getId(), false);
        messages.updateConversationTitle(conversation, assignment.getTitle());
        return new Started(conversation, agentRunId);
    }

    @Override
    public Poll poll(AssistantAssignmentRun run) {
        String conversation = run.getConversationId();
        if (conversation == null) return Poll.failed(AssignmentTexts.START_FAILED, null);
        String state;
        synchronized (inbox.conversationLock(conversation)) {
            if (orchestrator.activeRunId(conversation) != null || inbox.nextPending(conversation).isPresent()) {
                return Poll.running();
            }
            state = runStates.statusName(conversation);
            if (state == null) state = runRecords.findByConversationId(conversation)
                    .map(AgentRunRecord::getStatus).orElse(null);
        }
        if (state == null || AgentRunStateService.RunStatus.RUNNING.name().equals(state)) return Poll.running();
        ProjectAiMessage last = lastAssistant(conversation);
        if (AgentRunStateService.RunStatus.FINISHED.name().equals(state)) {
            // 草稿只用最后一轮的回答（走查 B1）；重启后拿不到就用落库的整段
            String text = AssignmentPrompt.finalAnswer(orchestrator.takeAssignmentFinalAnswer(conversation),
                    last == null ? "" : last.getContent(), run.getEntryTag());
            return !AssignmentPrompt.hasDocumentText(text, run.getEntryTag()) ? Poll.failed(AssignmentTexts.EMPTY, null) : Poll.finished(text);
        }
        if (AgentRunStateService.RunStatus.AWAITING_INPUT.name().equals(state)) {
            return Poll.needsInput(question(last));
        }
        // 退出时被取消的那一轮（走查 W2）与中断同样处理：没有结果、不自动重跑
        if (AgentRunStateService.RunStatus.INTERRUPTED.name().equals(state)
                || AgentRunStateService.RunStatus.CANCELLED.name().equals(state)) {
            return Poll.failed(AssignmentTexts.INTERRUPTED, null);
        }
        String notice = notice(last);
        String failureKey = orchestrator.takeAssignmentFailureKey(conversation);
        if (quotaFailure(failureKey, notice)) {
            return Poll.failed(AssignmentTexts.NO_BALANCE, null);
        }
        if (AgentOrchestrator.ASSIGNMENT_SIGNED_OUT.equals(failureKey)) {
            return Poll.failed(AssignmentTexts.NOT_SIGNED_IN, null);
        }
        if (AgentOrchestrator.ASSIGNMENT_MODEL_GONE.equals(failureKey)) {
            return Poll.failed(AssignmentTexts.MODEL_GONE, null);
        }
        // 花费闸（dev-board#2509）：月上限在运行中途到了 / 轮数到了
        if (AgentOrchestrator.ASSIGNMENT_CAP_REACHED.equals(failureKey)) return Poll.failed(AssignmentTexts.CAP_DURING_RUN, null);
        if (AgentOrchestrator.ASSIGNMENT_TOO_MANY_STEPS.equals(failureKey)) return Poll.failed(AssignmentTexts.TOO_MANY_STEPS, null);
        // 写稿那一轮没写出草稿（复审 18 R18-1）：失败，不存文件
        if (AgentOrchestrator.ASSIGNMENT_DRAFT_NOT_WRITTEN.equals(failureKey)) return Poll.failed(AssignmentTexts.DRAFT_NOT_WRITTEN, null);
        return Poll.failed(AssignmentTexts.MODEL_ERROR, notice);
    }

    /** 跑到一半额度用完（dev-board#2509）：编排器记下的提示键，或落库的那句额度提示原文。 */
    static boolean quotaFailure(String failureKey, String storedNotice) {
        return AiFailureNotices.isQuotaKey(failureKey) || AiFailureNotices.isQuotaNotice(storedNotice);
    }

    @Override
    public void cancel(AssistantAssignmentRun run) {
        String conversation = run.getConversationId();
        if (conversation == null) return;
        synchronized (inbox.conversationLock(conversation)) {
            for (var item : inbox.snapshot(conversation).items()) {
                if (AgentInboxService.PENDING.equals(item.state())) {
                    inbox.delete(conversation, item.id(), item.revision());
                }
            }
            orchestrator.setCancelled(conversation);
        }
    }

    private ProjectAiMessage lastAssistant(String conversation) {
        List<ProjectAiMessage> rows = messages.listByConversationId(conversation);
        for (int i = rows.size() - 1; i >= 0; i--) {
            if ("ASSISTANT".equals(rows.get(i).getRole())) return rows.get(i);
        }
        return null;
    }

    /** 编排器落库的失败提示（displayContent，带不可见标记）；没有就用正文里看得见的部分。 */
    static String notice(ProjectAiMessage last) {
        if (last == null) return null;
        String notice = last.getDisplayContent();
        if (notice != null && !notice.isBlank()) return notice.replace("\u2063", "").strip();
        String visible = AssignmentPrompt.visibleAnswer(last.getContent());
        return visible.isBlank() ? null : (visible.length() > 500 ? visible.substring(0, 500) + "…" : visible);
    }

    static String question(ProjectAiMessage last) {
        if (last == null || last.getContent() == null) return null;
        String content = last.getContent();
        Matcher tag = QUESTION_TAG.matcher(content);
        if (tag.find()) return tag.group(1).strip();
        Matcher arg = QUESTION_ARG.matcher(content);
        if (arg.find()) return arg.group(1).replace("\\\"", "\"").replace("\\n", " ").strip();
        String visible = AssignmentPrompt.visibleAnswer(content);
        return visible.isBlank() ? null : visible;
    }
}
