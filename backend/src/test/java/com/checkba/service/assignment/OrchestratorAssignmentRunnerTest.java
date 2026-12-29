// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.assignment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.model.entity.AgentRunRecord;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ConversationIssuanceService;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 跑到一半额度用完（dev-board#2509）要认成 NO_BALANCE，别的故障不能误认。 */
class OrchestratorAssignmentRunnerTest {

    private static Map<String, Map<String, String>> notices() throws Exception {
        try (InputStream in = OrchestratorAssignmentRunnerTest.class.getResourceAsStream("/i18n/ai-failure-notices.json")) {
            return com.checkba.brand.BrandConfig.get().resolveAll(
                    new ObjectMapper().readValue(in, new TypeReference<Map<String, Map<String, String>>>() { }));
        }
    }

    @Test
    void quotaKeysRecordedByTheOrchestratorAreQuota() {
        assertTrue(OrchestratorAssignmentRunner.quotaFailure("quotaExhausted", null));
        assertTrue(OrchestratorAssignmentRunner.quotaFailure("balanceTooLowForRequest", "whatever"));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("networkUnreachable", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("account", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure("platformCreditsUnavailable", null));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, null));
    }

    @Test
    void storedQuotaNoticeInAnyLanguageIsQuotaWithoutTheKey() throws Exception {
        Map<String, Map<String, String>> n = notices();
        for (String key : new String[] {"quotaExhausted", "balanceTooLowForRequest"}) {
            for (String text : n.get(key).values()) {
                assertTrue(OrchestratorAssignmentRunner.quotaFailure(null, text), key + ": " + text);
            }
        }
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, n.get("networkUnreachable").get("zh-CN")));
        assertFalse(OrchestratorAssignmentRunner.quotaFailure(null, "模型暂时不可用，请稍后重试"));
    }

    // ---------------------------------------------------------------- start / poll / cancel against fakes (复审 14)

    ConversationIssuanceService issuance;
    ProjectAiMessageService messages;
    AgentInboxService inbox;
    AgentOrchestrator orchestrator;
    AgentRunStateService runStates;
    AgentRunRecordRepository records;
    OrchestratorAssignmentRunner runner;
    AssistantAssignmentRun run;
    AssistantAssignment assignment;

    @BeforeEach
    void setUp() {
        issuance = mock(ConversationIssuanceService.class);
        messages = mock(ProjectAiMessageService.class);
        inbox = mock(AgentInboxService.class);
        orchestrator = mock(AgentOrchestrator.class);
        runStates = mock(AgentRunStateService.class);
        records = mock(AgentRunRecordRepository.class);
        runner = new OrchestratorAssignmentRunner(issuance, messages, inbox, orchestrator, runStates, records,
                mock(ChatModelFactory.class));
        when(inbox.conversationLock(any())).thenReturn(new Object());
        when(inbox.nextPending(any())).thenReturn(Optional.empty());
        run = new AssistantAssignmentRun();
        run.setId(41L);
        run.setUserId(3L);
        run.setProjectId(7L);
        run.setConversationId("conv-a");
        assignment = new AssistantAssignment();
        assignment.setTitle("新文件摘要");
        assignment.setModelId("deepseek/deepseek-v4-flash");
        assignment.setAppLanguage("zh-CN");
    }

    private static ProjectAiMessage assistant(String content, String display) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setRole("ASSISTANT");
        m.setContent(content);
        m.setDisplayContent(display);
        return m;
    }

    @Test
    void theAnsweringModelIsReadFromTheStoredAnswer() {
        ProjectAiMessage answer = assistant("好的", null);
        when(messages.listByConversationId("conv-a")).thenReturn(java.util.List.of(answer));
        assertNull(runner.answeredModel(run));
        answer.setAnsweredModel("Kimi K3");
        assertEquals("Kimi K3", runner.answeredModel(run));
    }

    @Test
    void issueUsesTheAssignmentScope() {
        when(issuance.issue(3L, 7L, ConversationIssuanceService.ASSIGNMENT_SCOPE)).thenReturn("conv-new");
        assertEquals("conv-new", runner.issue(run, assignment));
    }

    @Test
    void startSubmitsAnAskRunWithNoEditorAndTheAssignmentsModel() {
        AgentInboxItem item = new AgentInboxItem();
        item.setId("item-1");
        item.setState(AgentInboxService.PENDING);
        when(inbox.submit(any(), eq(3L))).thenReturn(item);
        when(orchestrator.acceptInboxSubmission("item-1", false)).thenReturn("agent-run-1");

        AssignmentRunner.Started started = runner.start(run, assignment, "PROMPT", "conv-a");

        ArgumentCaptor<AgentChatRequest> req = ArgumentCaptor.forClass(AgentChatRequest.class);
        verify(inbox).submit(req.capture(), eq(3L));
        assertEquals("ASK", req.getValue().getMode());
        assertEquals("none", req.getValue().getClientCapability());
        assertEquals("conv-a", req.getValue().getConversationId());
        assertEquals("PROMPT", req.getValue().getMessage());
        assertEquals("deepseek/deepseek-v4-flash", req.getValue().getModel());
        assertEquals("assignment-run-41", req.getValue().getClientRequestId());
        assertEquals("agent-run-1", started.agentRunId());
        verify(messages).updateConversationTitle("conv-a", "新文件摘要");
    }

    @Test
    void aStoredModelThatIsNoLongerOfferedIsSubmittedUnchanged() {
        assignment.setModelId("qwen/qwen3.8-max");
        AgentInboxItem item = new AgentInboxItem();
        item.setId("item-1");
        item.setState(AgentInboxService.PENDING);
        when(inbox.submit(any(), eq(3L))).thenReturn(item);
        when(orchestrator.acceptInboxSubmission("item-1", false)).thenReturn("agent-run-1");
        runner.start(run, assignment, "PROMPT", "conv-a");
        ArgumentCaptor<AgentChatRequest> req = ArgumentCaptor.forClass(AgentChatRequest.class);
        verify(inbox).submit(req.capture(), eq(3L));
        assertEquals("qwen/qwen3.8-max", req.getValue().getModel());
    }

    @Test
    void aWithdrawnSubmissionIsNotStarted() {
        AgentInboxItem item = new AgentInboxItem();
        item.setId("item-2");
        item.setState(AgentInboxService.DELETED);
        when(inbox.submit(any(), any())).thenReturn(item);
        assertThrows(IllegalStateException.class, () -> runner.start(run, assignment, "P", "conv-a"));
        verify(orchestrator, never()).acceptInboxSubmission(any(), anyBoolean());
    }

    @Test
    void pollRunningWhileTheTurnIsActiveOrQueued() {
        when(orchestrator.activeRunId("conv-a")).thenReturn("agent-run-1");
        assertEquals(AssignmentRunner.State.RUNNING, runner.poll(run).state());
        when(orchestrator.activeRunId("conv-a")).thenReturn(null);
        when(inbox.nextPending("conv-a")).thenReturn(Optional.of(new AgentInboxItem()));
        assertEquals(AssignmentRunner.State.RUNNING, runner.poll(run).state());
    }

    @Test
    void pollFinishedReturnsTheVisibleAnswerAndEmptyIsAFailure() {
        when(runStates.statusName("conv-a")).thenReturn("FINISHED");
        when(messages.listByConversationId("conv-a")).thenReturn(List.of(
                assistant("<process name=\"x\"><tool_code>t()</tool_code></process><final># 摘要</final>", null)));
        AssignmentRunner.Poll p = runner.poll(run);
        assertEquals(AssignmentRunner.State.FINISHED, p.state());
        assertEquals("# 摘要", p.text());

        when(messages.listByConversationId("conv-a")).thenReturn(List.of(assistant("<process>x</process>", null)));
        assertEquals(AssignmentTexts.EMPTY, runner.poll(run).code());
    }

    @Test
    void pollFallsBackToThePersistedRunRecordAfterARestart() {
        when(runStates.statusName("conv-a")).thenReturn(null);
        AgentRunRecord record = new AgentRunRecord();
        record.setStatus("INTERRUPTED");
        when(records.findByConversationId("conv-a")).thenReturn(Optional.of(record));
        assertEquals(AssignmentTexts.INTERRUPTED, runner.poll(run).code());
    }

    @Test
    void pollAwaitingInputCarriesTheQuestion() {
        when(runStates.statusName("conv-a")).thenReturn("AWAITING_INPUT");
        when(messages.listByConversationId("conv-a")).thenReturn(List.of(
                assistant("<question kind=\"ask_user\">要哪份合同？</question>", null)));
        AssignmentRunner.Poll p = runner.poll(run);
        assertEquals(AssignmentRunner.State.NEEDS_INPUT, p.state());
        assertEquals("要哪份合同？", p.text());
    }

    @Test
    void pollErrorsMapToNoBalanceSignedOutOrModelError() {
        when(runStates.statusName("conv-a")).thenReturn("ERROR");
        when(messages.listByConversationId("conv-a")).thenReturn(List.of(assistant("出错了", "\u2063模型出错")));

        when(orchestrator.takeAssignmentFailureKey("conv-a")).thenReturn("quotaExhausted");
        assertEquals(AssignmentTexts.NO_BALANCE, runner.poll(run).code());

        // 复审 6: signed out / not connected is an account reason, not a model error
        when(orchestrator.takeAssignmentFailureKey("conv-a")).thenReturn(AgentOrchestrator.ASSIGNMENT_SIGNED_OUT);
        assertEquals(AssignmentTexts.NOT_SIGNED_IN, runner.poll(run).code());

        // 走查 i: the instruction's model is gone -> its own code, so the engine pauses instead of failing every trigger
        when(orchestrator.takeAssignmentFailureKey("conv-a")).thenReturn(AgentOrchestrator.ASSIGNMENT_MODEL_GONE);
        assertEquals(AssignmentTexts.MODEL_GONE, runner.poll(run).code());

        when(orchestrator.takeAssignmentFailureKey("conv-a")).thenReturn(null);
        AssignmentRunner.Poll p = runner.poll(run);
        assertEquals(AssignmentTexts.MODEL_ERROR, p.code());
        assertEquals("模型出错", p.text());
    }

    @Test
    void aGoneModelIsRecordedUnderItsOwnKey() {
        assertEquals(AgentOrchestrator.ASSIGNMENT_MODEL_GONE, AgentOrchestrator.assignmentAccountKeyForTests(
                new com.checkba.service.account.AccountException(com.checkba.service.account.AccountException.Kind.CONFLICT,
                        "所选模型已不可用", com.checkba.service.ai.PlatformModelCatalog.MODEL_UNAVAILABLE_REASON)));
    }

    @Test
    void noConversationMeansItNeverStarted() {
        run.setConversationId(null);
        assertEquals(AssignmentTexts.START_FAILED, runner.poll(run).code());
    }

    @Test
    void cancelDropsPendingInputAndStopsTheTurn() {
        AgentInboxService.ItemView pending = new AgentInboxService.ItemView("i-1", "m", null, "queue", AgentInboxService.PENDING,
                0, 5, null, null, null, null, null);
        AgentInboxService.ItemView applied = new AgentInboxService.ItemView("i-0", "m", null, "queue", "applied",
                0, 2, null, null, null, null, null);
        when(inbox.snapshot("conv-a")).thenReturn(new AgentInboxService.Snapshot(List.of(applied, pending), null, null));

        runner.cancel(run);

        verify(inbox).delete("conv-a", "i-1", 5);
        verify(inbox, never()).delete(eq("conv-a"), eq("i-0"), anyLong());
        verify(orchestrator).setCancelled("conv-a");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进：没读完的原因各说各的——步数上限、逐份核查停下、单次花费上限")
    void theStoppedReadingReasonIsTheRealOne() {
        AssistantAssignmentRun run = new AssistantAssignmentRun();
        run.setConversationId("conv-why");
        assertNull(runner.stoppedReadingReason(run));
        when(orchestrator.assignmentStoppedReadingReason("conv-why")).thenReturn(AgentOrchestrator.STOPPED_READING_SPEND);
        assertEquals(AssignmentTexts.STOPPED_SPEND, runner.stoppedReadingReason(run));
        com.checkba.service.ai.FileReadLedger.arm("conv-why");
        try {
            com.checkba.service.ai.FileReadLedger.markStopped("conv-why");
            assertEquals(AssignmentTexts.STOPPED_REVIEW, runner.stoppedReadingReason(run), "the review stopped first");
            when(orchestrator.assignmentStoppedReadingReason("conv-why")).thenReturn(AgentOrchestrator.STOPPED_READING_ROUNDS);
            assertEquals(AssignmentTexts.STOPPED_ROUNDS, runner.stoppedReadingReason(run));
            assertTrue(runner.stoppedReadingAtLimit(run));
        } finally {
            com.checkba.service.ai.FileReadLedger.forget("conv-why");
        }
    }
}
