// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.controller.AssignmentController;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.LocalProjectFileChangeService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Round-2 standing-assignment P0/P1 backend fixes (dev-board#2509, item 342). */
class AssignmentR2FixesTest {

    @AfterEach
    void reset() {
        LangText.reset();
    }

    @Test
    void defect1And7_lastRunViewIncludesStartedAtTriggerLabelAndDecision() {
        AssistantAssignmentRepository assignments = mock(AssistantAssignmentRepository.class);
        AssistantAssignmentRunRepository runs = mock(AssistantAssignmentRunRepository.class);
        ProjectMemberService members = mock(ProjectMemberService.class);
        AssignmentCost cost = mock(AssignmentCost.class);
        when(cost.monthSpent(any(), any())).thenReturn(new AssignmentCost.Money(4, "USD", false, false));

        AssignmentService service = new AssignmentService(assignments, runs, members,
                mock(ProjectRepository.class), mock(ProjectFileRepository.class),
                mock(AssistantAssignmentSeenFileRepository.class), cost);

        AssistantAssignment a = new AssistantAssignment();
        a.setId(5L);
        a.setProjectId(7L);
        a.setUserId(3L);
        a.setTitle("新文件摘要与风险清单");
        a.setInstruction("先出摘要和风险清单");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");

        AssistantAssignmentRun running = new AssistantAssignmentRun();
        running.setId(9L);
        running.setAssignmentId(5L);
        running.setProjectId(7L);
        running.setUserId(3L);
        running.setStatus(AssistantAssignmentRun.RUNNING);
        running.setTriggerType(AssistantAssignment.NEW_FILE);
        running.setTriggerDetail("{\"files\":[{\"id\":101,\"name\":\"被告答辩状（虚构）.docx\"}]}");
        running.setQueuedAt(LocalDateTime.of(2026, 12, 19, 21, 59, 0));
        running.setStartedAt(LocalDateTime.of(2026, 12, 19, 21, 59, 15));
        when(runs.findByAssignmentIdAndStatus(5L, AssistantAssignmentRun.RUNNING)).thenReturn(List.of(running));

        Map<String, Object> view = service.assignmentView(a);
        @SuppressWarnings("unchecked")
        Map<String, Object> lastRun = (Map<String, Object>) view.get("lastRun");
        assertNotNull(lastRun);
        assertEquals("RUNNING", lastRun.get("status"));
        assertEquals("被告答辩状（虚构）.docx", lastRun.get("triggerLabel"));
        assertEquals(running.getStartedAt(), lastRun.get("startedAt"));
        assertEquals(running.getQueuedAt(), lastRun.get("queuedAt"));

        // Finished run includes decision so UI can display 已完成 / 已接受 / 已忽略
        when(runs.findByAssignmentIdAndStatus(5L, AssistantAssignmentRun.RUNNING)).thenReturn(List.of());
        when(runs.findByAssignmentIdAndStatus(5L, AssistantAssignmentRun.QUEUED)).thenReturn(List.of());
        AssistantAssignmentRun done = new AssistantAssignmentRun();
        done.setId(10L);
        done.setAssignmentId(5L);
        done.setStatus(AssistantAssignmentRun.SUCCEEDED);
        done.setDecision(AssistantAssignmentRun.ACCEPTED);
        done.setFinishedAt(LocalDateTime.of(2026, 12, 19, 22, 0, 0));
        when(runs.findFirstByAssignmentIdAndStatusInOrderByFinishedAtDesc(eq(5L), any())).thenReturn(Optional.of(done));

        @SuppressWarnings("unchecked")
        Map<String, Object> doneView = (Map<String, Object>) service.assignmentView(a).get("lastRun");
        assertEquals("ACCEPTED", doneView.get("decision"));
    }

    @Test
    void defect3_confirmationCardCarriesAssignmentConfirmKindInEventAndMarkup() {
        AskUserQuestion q = AssignmentConfirmation.question(
                "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}", "ask-9", "$5.00");
        assertEquals("assignment", q.confirmKind());
        assertTrue(q.toEventJson().contains("\"confirmKind\":\"assignment\""), q.toEventJson());
        assertTrue(q.toMarkup().contains("confirm=\"assignment\""), q.toMarkup());
    }

    private AgentInboxService realInboxService(Map<String, AgentInboxItem> table) {
        AgentInboxItemRepository repo = mock(AgentInboxItemRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            AgentInboxItem item = inv.getArgument(0);
            table.put(item.getId(), item);
            return item;
        });
        when(repo.findByRunIdAndState(anyString(), anyString())).thenAnswer(inv -> table.values().stream()
                .filter(i -> Objects.equals(i.getRunId(), inv.getArgument(0))
                        && Objects.equals(i.getState(), inv.getArgument(1)))
                .toList());
        when(repo.findByConversationIdOrderByPositionAscCreatedAtAsc(anyString())).thenAnswer(inv -> table.values().stream()
                .filter(i -> Objects.equals(i.getConversationId(), inv.getArgument(0)))
                .toList());
        AgentRunStateService states = mock(AgentRunStateService.class);
        return new AgentInboxService(repo, mock(SseEmitterService.class), states);
    }

    private static AgentInboxItem appliedRow(String id, String convId, String runId, Long projectId, Long userId) {
        AgentInboxItem row = new AgentInboxItem();
        row.setId(id);
        row.setConversationId(convId);
        row.setRunId(runId);
        row.setProjectId(projectId);
        row.setUserId(userId);
        row.setState(AgentInboxService.APPLIED);
        row.setAppliedSequence(1L);
        row.setRequestJson("{}");
        row.setCreatedAt(LocalDateTime.of(2026, 12, 19, 21, 55, 0));
        row.setUpdatedAt(LocalDateTime.of(2026, 12, 19, 21, 55, 0));
        return row;
    }

    @Test
    void defect3_confirmCardEndpointSavesOrCancelsDeterministicallyAndIdempotently() {
        AssistantAssignmentRepository assignments = mock(AssistantAssignmentRepository.class);
        AssistantAssignmentRunRepository runs = mock(AssistantAssignmentRunRepository.class);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(7L, 3L)).thenReturn(true);
        when(members.isClient(7L, 3L)).thenReturn(false);
        AssignmentCost cost = mock(AssignmentCost.class);
        when(cost.accountCurrency()).thenReturn("USD");
        when(cost.defaultCapCents("USD")).thenReturn(500L);
        when(cost.monthSpent(any(), any())).thenReturn(new AssignmentCost.Money(0, "USD", false, false));
        when(assignments.save(any())).thenAnswer(inv -> {
            AssistantAssignment a = inv.getArgument(0);
            if (a.getId() == null) a.setId(42L);
            return a;
        });

        AssignmentService service = new AssignmentService(assignments, runs, members,
                mock(ProjectRepository.class), mock(ProjectFileRepository.class),
                mock(AssistantAssignmentSeenFileRepository.class), cost);
        Map<String, AgentInboxItem> inboxTable = new LinkedHashMap<>();
        inboxTable.put("row-1", appliedRow("row-1", "conv-1", "run-1", 7L, 3L));
        inboxTable.put("row-2", appliedRow("row-2", "conv-2", "run-2", 7L, 3L));
        AgentInboxService inbox = realInboxService(inboxTable);
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        AgentRunStateService runState = mock(AgentRunStateService.class);
        SseEmitterService sse = mock(SseEmitterService.class);

        String args = "{\"title\":\"新文件摘要与风险清单\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}";
        inbox.rememberPendingCall("run-1", "ask-1", new AgentInboxService.PendingCall(AssignmentConfirmation.TOOL, args));
        inbox.rememberPendingCall("run-2", "ask-2", new AgentInboxService.PendingCall(AssignmentConfirmation.TOOL, args));

        AssignmentController controller = new AssignmentController(service, cost);
        controller.setConfirmCardDeps(inbox, messages, runState, sse);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s1")).thenReturn(3L);

            var resp = controller.confirmCard(Map.of(
                    "conversationId", "conv-1",
                    "projectId", 7L,
                    "questionId", "ask-1",
                    "decision", "CONFIRM"
            ), "s1");
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) resp.getBody().get("data");
            assertEquals("CONFIRMED", data.get("status"));
            assertTrue(String.valueOf(data.get("reply")).startsWith("交办已设好："), String.valueOf(data.get("reply")));
            assertNotNull(data.get("assignment"));
            verify(assignments, times(1)).save(any());
            verify(messages, times(1)).saveMessage(eq("7"), eq(3L), eq("conv-1"), eq("ASSISTANT"), startsWith("交办已设好："));

            // Double-click returns ALREADY_HANDLED without creating a duplicate assignment
            var dup = controller.confirmCard(Map.of(
                    "conversationId", "conv-1",
                    "projectId", 7L,
                    "questionId", "ask-1",
                    "decision", "CONFIRM"
            ), "s1");
            @SuppressWarnings("unchecked")
            Map<String, Object> dupData = (Map<String, Object>) dup.getBody().get("data");
            assertEquals("ALREADY_HANDLED", dupData.get("status"));
            verify(assignments, times(1)).save(any());

            // Cancel path creates nothing and clears pending call
            var cancelResp = controller.confirmCard(Map.of(
                    "conversationId", "conv-2",
                    "projectId", 7L,
                    "questionId", "ask-2",
                    "decision", "CANCEL"
            ), "s1");
            @SuppressWarnings("unchecked")
            Map<String, Object> cancelData = (Map<String, Object>) cancelResp.getBody().get("data");
            assertEquals("CANCELLED", cancelData.get("status"));
            assertNull(cancelData.get("assignment"));
            verify(assignments, times(1)).save(any());
        }
    }

    @Test
    void sf1_realAgentInboxServiceRejectsCrossUserCrossProjectAndWrongToolWithoutConsuming() {
        Map<String, AgentInboxItem> inboxTable = new LinkedHashMap<>();
        inboxTable.put("row-assign", appliedRow("row-assign", "conv-a", "run-a", 7L, 3L));
        inboxTable.put("row-trash", appliedRow("row-trash", "conv-t", "run-t", 7L, 3L));
        AgentInboxService inbox = realInboxService(inboxTable);

        String assignArgs = "{\"title\":\"新文件摘要\",\"instruction\":\"出摘要\",\"triggerType\":\"NEW_FILE\"}";
        inbox.rememberPendingCall("run-a", "ask-a", new AgentInboxService.PendingCall(AssignmentConfirmation.TOOL, assignArgs));
        inbox.rememberPendingCall("run-t", "ask-t", new AgentInboxService.PendingCall("move_to_trash", "{\"fileIds\":[9]}"));

        // Cross-user and cross-project attempts return null and preserve the pending call
        assertNull(inbox.takePendingCallByQuestionId("conv-a", 7L, 999L, "ask-a", AssignmentConfirmation.TOOL));
        assertNull(inbox.takePendingCallByQuestionId("conv-a", 888L, 3L, "ask-a", AssignmentConfirmation.TOOL));

        // Wrong tool throws BEFORE consuming _pendingCall, so the real tool can still claim it
        assertThrows(IllegalArgumentException.class, () ->
                inbox.takePendingCallByQuestionId("conv-t", 7L, 3L, "ask-t", AssignmentConfirmation.TOOL));
        AgentInboxService.PendingCall trashCall = inbox.takePendingCallByQuestionId("conv-t", 7L, 3L, "ask-t", "move_to_trash");
        assertNotNull(trashCall, "wrong-tool check must not destroy another tool's pending confirmation");
        assertEquals("move_to_trash", trashCall.tool());

        // Real owner/project/tool still claims the assignment pending call cleanly
        AgentInboxService.PendingCall assignCall = inbox.takePendingCallByQuestionId("conv-a", 7L, 3L, "ask-a", AssignmentConfirmation.TOOL);
        assertNotNull(assignCall);
        assertEquals(AssignmentConfirmation.TOOL, assignCall.tool());
        assertNull(inbox.takePendingCallByQuestionId("conv-a", 7L, 3L, "ask-a", AssignmentConfirmation.TOOL));
    }

    @Test
    void sf1_confirmCardPreservesPendingCallWhenCreateFailsSoRetrySucceeds() {
        AssistantAssignmentRepository assignments = mock(AssistantAssignmentRepository.class);
        AssistantAssignmentRunRepository runs = mock(AssistantAssignmentRunRepository.class);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(7L, 3L)).thenReturn(true);
        when(members.isClient(7L, 3L)).thenReturn(false);
        AssignmentCost cost = mock(AssignmentCost.class);
        when(cost.accountCurrency()).thenReturn("USD");
        when(cost.defaultCapCents("USD")).thenReturn(500L);
        when(cost.monthSpent(any(), any())).thenReturn(new AssignmentCost.Money(0, "USD", false, false));
        AtomicInteger attempts = new AtomicInteger();
        when(assignments.save(any())).thenAnswer(inv -> {
            if (attempts.incrementAndGet() == 1) {
                throw new RuntimeException("transient database busy");
            }
            AssistantAssignment a = inv.getArgument(0);
            a.setId(55L);
            return a;
        });

        AssignmentService service = new AssignmentService(assignments, runs, members,
                mock(ProjectRepository.class), mock(ProjectFileRepository.class),
                mock(AssistantAssignmentSeenFileRepository.class), cost);
        Map<String, AgentInboxItem> inboxTable = new LinkedHashMap<>();
        inboxTable.put("row-retry", appliedRow("row-retry", "conv-r", "run-r", 7L, 3L));
        AgentInboxService inbox = realInboxService(inboxTable);
        String args = "{\"title\":\"新文件摘要\",\"instruction\":\"出摘要\",\"triggerType\":\"NEW_FILE\"}";
        inbox.rememberPendingCall("run-r", "ask-r", new AgentInboxService.PendingCall(AssignmentConfirmation.TOOL, args));

        AssignmentController controller = new AssignmentController(service, cost);
        controller.setConfirmCardDeps(inbox, mock(ProjectAiMessageService.class),
                mock(AgentRunStateService.class), mock(SseEmitterService.class));

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s1")).thenReturn(3L);

            // First click fails transiently inside assignments.create(...)
            assertThrows(RuntimeException.class, () -> controller.confirmCard(Map.of(
                    "conversationId", "conv-r",
                    "projectId", 7L,
                    "questionId", "ask-r",
                    "decision", "CONFIRM"
            ), "s1"));

            // Retry MUST still find _pendingCall intact and persist the assignment (not ALREADY_HANDLED)
            var retryResp = controller.confirmCard(Map.of(
                    "conversationId", "conv-r",
                    "projectId", 7L,
                    "questionId", "ask-r",
                    "decision", "CONFIRM"
            ), "s1");
            @SuppressWarnings("unchecked")
            Map<String, Object> retryData = (Map<String, Object>) retryResp.getBody().get("data");
            assertEquals("CONFIRMED", retryData.get("status"));
            assertNotNull(retryData.get("assignment"));
            verify(assignments, times(2)).save(any());

            // Subsequent click after true persistence returns ALREADY_HANDLED
            var afterResp = controller.confirmCard(Map.of(
                    "conversationId", "conv-r",
                    "projectId", 7L,
                    "questionId", "ask-r",
                    "decision", "CONFIRM"
            ), "s1");
            @SuppressWarnings("unchecked")
            Map<String, Object> afterData = (Map<String, Object>) afterResp.getBody().get("data");
            assertEquals("ALREADY_HANDLED", afterData.get("status"));
        }
    }

    @Test
    void defect10_defaultDraftFilenameIsShortAndOmitsTimestampUnlessCollision() {
        ProjectFileService fileService = mock(ProjectFileService.class);
        ProjectFileRepository repo = mock(ProjectFileRepository.class);
        AiDocxExportService docx = mock(AiDocxExportService.class);
        AssignmentOutputs outputs = new AssignmentOutputs(fileService, repo, docx,
                mock(ProjectStorageResolver.class), mock(LocalProjectFileChangeService.class));

        ProjectFile folder = new ProjectFile();
        folder.setId(50L);
        when(fileService.ensureFolderPath(eq(7L), any(), any())).thenReturn(folder);
        List<ProjectFile> inFolder = new ArrayList<>();
        when(repo.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(7L, 50L)).thenReturn(inFolder);
        when(docx.exportMarkdownToDocxComplete(eq(7L), eq(50L), any(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> {
                    ProjectFile f = new ProjectFile();
                    f.setId(900L + inFolder.size());
                    f.setName(inv.getArgument(3));
                    f.setMetaJson(inv.getArgument(5));
                    inFolder.add(f);
                    return f;
                });

        AssistantAssignment a = new AssistantAssignment();
        a.setId(4L);
        a.setTitle("新文件摘要与风险清单");

        AssistantAssignmentRun run1 = new AssistantAssignmentRun();
        run1.setId(77L);
        run1.setProjectId(7L);
        run1.setStartedAt(LocalDateTime.of(2026, 12, 19, 21, 59));

        ProjectFile first = outputs.save(a, run1,
                new AssignmentPrompt.Entry("被告答辩状摘要与风险清单", "已出摘要。", null, "正文"),
                LocalDateTime.of(2026, 12, 19, 22, 0));
        assertFalse(first.getName().contains("2026-12-19"), "default filename must not embed full ISO date: " + first.getName());
        assertFalse(first.getName().contains("2159"), "default filename must omit time suffix when no collision: " + first.getName());
        assertTrue(first.getName().endsWith(".docx"));
        assertTrue(first.getName().contains("草稿"), "draft filename should clearly indicate it is a draft: " + first.getName());

        // Second run with the same title collides -> appends compact time suffix
        AssistantAssignmentRun run2 = new AssistantAssignmentRun();
        run2.setId(78L);
        run2.setProjectId(7L);
        run2.setStartedAt(LocalDateTime.of(2026, 12, 19, 21, 59));
        ProjectFile second = outputs.save(a, run2,
                new AssignmentPrompt.Entry("被告答辩状摘要与风险清单", "已出摘要。", null, "正文"),
                LocalDateTime.of(2026, 12, 19, 22, 0));
        assertNotEquals(first.getName(), second.getName());
        assertTrue(second.getName().contains("2159"), "collision appends compact time suffix: " + second.getName());
        assertFalse(second.getName().contains("2026-12-19"), "even collision suffix stays compact: " + second.getName());
    }

    /** 案件名里的双向控制符、零宽字符能让卡片看起来是另一个案件（dev-board#2588 复审）。 */
    @Test
    void theCardShowsNamesWithoutHiddenControlCharacters() {
        AskUserQuestion q = AssignmentConfirmation.question(
                "{\"title\":\"摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}", "q", "$5.00", null,
                java.time.LocalDate.of(2027, 1, 1), "\u2066诉讼\u200B助理", "张三\u202E案\n案件：李四案");
        assertTrue(q.question().contains("交给：诉讼 助理\n") && q.question().contains("案件：张三 案 案件：李四案\n"), q.question());
        assertFalse(q.question().codePoints().anyMatch(cp -> Character.getType(cp) == Character.FORMAT), q.question());
    }
}
