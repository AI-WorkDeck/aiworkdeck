// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.controller.AssignmentController;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectFile;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
        AgentInboxService inbox = mock(AgentInboxService.class);
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        AgentRunStateService runState = mock(AgentRunStateService.class);
        SseEmitterService sse = mock(SseEmitterService.class);

        String args = "{\"title\":\"新文件摘要与风险清单\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}";
        when(inbox.takePendingCallByQuestionId("conv-1", 7L, 3L, "ask-1"))
                .thenReturn(new AgentInboxService.PendingCall("create_assignment", args))
                .thenReturn(null); // second click must be idempotent / no-op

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

            // Cancel path creates nothing
            when(inbox.takePendingCallByQuestionId("conv-2", 7L, 3L, "ask-2"))
                    .thenReturn(new AgentInboxService.PendingCall("create_assignment", args));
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
        when(docx.exportMarkdownToDocxComplete(eq(7L), eq(50L), any(), anyString(), anyString(), anyString()))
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
}
