// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 交办接口（dev-board#2509）：只有创建人看得到、改得了，且须仍能读该项目、不是客户。 */
class AssignmentControllerTest {

    static final Long OWNER = 3L;
    static final Long OTHER = 4L;
    static final Long CLIENT = 5L;

    AssistantAssignmentRepository assignments;
    AssistantAssignmentRunRepository runs;
    ProjectMemberService members;
    AssignmentController controller;
    MockedStatic<AuthController> auth;
    AssistantAssignment a;
    AssistantAssignmentRun r;

    @BeforeEach
    void setUp() {
        LangText.reset();
        assignments = mock(AssistantAssignmentRepository.class);
        runs = mock(AssistantAssignmentRunRepository.class);
        members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        when(members.isClient(7L, CLIENT)).thenReturn(true);
        AssignmentCost cost = mock(AssignmentCost.class);
        when(cost.monthSpent(any(), any())).thenReturn(new AssignmentCost.Money(0, "USD", false, false));
        AssignmentService service = new AssignmentService(assignments, runs, members, mock(ProjectRepository.class),
                mock(ProjectFileRepository.class), mock(com.checkba.repository.AssistantAssignmentSeenFileRepository.class), cost);
        controller = new AssignmentController(service, cost);
        auth = mockStatic(AuthController.class);
        auth.when(() -> AuthController.getUserIdFromSession("owner")).thenReturn(OWNER);
        auth.when(() -> AuthController.getUserIdFromSession("other")).thenReturn(OTHER);
        auth.when(() -> AuthController.getUserIdFromSession("client")).thenReturn(CLIENT);
        auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);

        a = new AssistantAssignment();
        a.setId(1L);
        a.setProjectId(7L);
        a.setUserId(OWNER);
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setCreatedAt(LocalDateTime.now());
        when(assignments.findById(1L)).thenReturn(Optional.of(a));
        when(assignments.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // 修改走乐观锁的定点更新（dev-board#2509 review 3）：mock 仓库按「没被别处改过」回 1
        when(assignments.saveIfUnchanged(any(), org.mockito.ArgumentMatchers.anyLong(), any())).thenReturn(1);
        when(assignments.findByProjectIdAndUserIdAndStateNotOrderByCreatedAtDesc(eq(7L), eq(OWNER), any())).thenReturn(List.of(a));

        r = new AssistantAssignmentRun();
        r.setId(11L);
        r.setAssignmentId(1L);
        r.setProjectId(7L);
        r.setUserId(OWNER);
        r.setStatus(AssistantAssignmentRun.FAILED);
        r.setFailureCode("MODEL_ERROR");
        r.setTriggerType(AssistantAssignment.NEW_FILE);
        r.setQueuedAt(LocalDateTime.now());
        when(runs.findById(11L)).thenReturn(Optional.of(r));
        when(runs.updateDecision(anyLong(), anyString())).thenReturn(1);
    }

    @AfterEach
    void tearDown() {
        auth.close();
        LangText.reset();
    }

    @Test
    void ownerSeesTheListAndTheEntry() {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) controller.list(7L, "owner").getBody().get("data");
        assertEquals(1, rows.size());
        assertEquals("新文件摘要", rows.get(0).get("title"));
        assertTrue(rows.get(0).containsKey("spentMonth"));
        @SuppressWarnings("unchecked")
        Map<String, Object> entry = (Map<String, Object>) controller.entry(11L, "owner").getBody().get("data");
        assertEquals(Boolean.TRUE, entry.get("canRetry"));
        assertNotNull(entry.get("failure"));
    }

    @Test
    void anotherUserIsRefusedEverywhere() {
        assertThrows(IllegalArgumentException.class, () -> controller.entry(11L, "other"));
        assertThrows(IllegalArgumentException.class, () -> controller.update(1L, Map.of("state", "PAUSED"), "other"));
        assertThrows(IllegalArgumentException.class, () -> controller.delete(1L, "other"));
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "ACCEPTED"), "other"));
        assertThrows(IllegalArgumentException.class, () -> controller.retry(11L, "other"));
        verify(runs, never()).updateDecision(anyLong(), any());
        verify(runs, never()).saveAndFlush(any());
        verify(assignments, never()).save(any());
    }

    @Test
    void clientsAndUsersWithoutProjectAccessAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> controller.list(7L, "client"));
        when(members.hasReadPermission(7L, OWNER)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> controller.list(7L, "owner"));
        assertThrows(IllegalArgumentException.class, () -> controller.entry(11L, "owner"));
    }

    @Test
    void signedOutIsRefusedAsUnauthenticated() {
        // UnauthorizedException → GlobalExceptionHandler code 4010, which the frontend treats as an expired session
        assertThrows(com.checkba.exception.UnauthorizedException.class, () -> controller.list(7L, null));
        assertThrows(com.checkba.exception.UnauthorizedException.class, () -> controller.entry(11L, null));
    }

    @Test
    void registeredOnlyInDesktopLocalMode() {
        org.springframework.boot.autoconfigure.condition.ConditionalOnProperty c =
                AssignmentController.class.getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertNotNull(c, "team-server / cloud deployments must not expose the assignment endpoints");
        assertArrayEquals(new String[] {"security.local-mode"}, c.name());
        assertEquals("true", c.havingValue());
    }

    @Test
    void ownerCanPauseAndDecide() {
        controller.update(1L, Map.of("state", "PAUSED"), "owner");
        assertEquals(AssistantAssignment.PAUSED, a.getState());
        assertEquals("USER", a.getPausedReason());
        controller.decide(11L, Map.of("decision", "IGNORED"), "owner");
        verify(runs).updateDecision(11L, AssistantAssignmentRun.IGNORED);
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "MAYBE"), "owner"));
    }

    @Test
    void ownerCanReopenIgnoredEntryToPendingAndAnotherUserIsRefused() {
        r.setStatus(AssistantAssignmentRun.SUCCEEDED);
        r.setDecision(AssistantAssignmentRun.IGNORED);
        controller.decide(11L, Map.of("decision", "PENDING"), "owner");
        verify(runs).updateDecision(11L, AssistantAssignmentRun.PENDING);

        // Idempotent when already PENDING
        r.setDecision(AssistantAssignmentRun.PENDING);
        controller.decide(11L, Map.of("decision", "PENDING"), "owner");
        verify(runs, times(2)).updateDecision(11L, AssistantAssignmentRun.PENDING);

        // ACCEPTED entries cannot be reverted via PENDING or overwritten via IGNORED
        r.setDecision(AssistantAssignmentRun.ACCEPTED);
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "PENDING"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "IGNORED"), "owner"));
        // Repeat ACCEPTED stays idempotent
        assertDoesNotThrow(() -> controller.decide(11L, Map.of("decision", "ACCEPTED"), "owner"));

        // Concurrent TOCTOU: PENDING passes initial read before another thread commits ACCEPTED; SQL returns 0 rows
        r.setDecision(AssistantAssignmentRun.PENDING);
        AssistantAssignmentRun concurrentlyAccepted = new AssistantAssignmentRun();
        concurrentlyAccepted.setId(11L);
        concurrentlyAccepted.setAssignmentId(1L);
        concurrentlyAccepted.setProjectId(7L);
        concurrentlyAccepted.setUserId(OWNER);
        concurrentlyAccepted.setStatus(AssistantAssignmentRun.SUCCEEDED);
        concurrentlyAccepted.setDecision(AssistantAssignmentRun.ACCEPTED);
        when(runs.updateDecision(11L, AssistantAssignmentRun.PENDING)).thenReturn(0);
        when(runs.findById(11L)).thenReturn(Optional.of(r), Optional.of(concurrentlyAccepted));
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "PENDING"), "owner"));
        when(runs.findById(11L)).thenReturn(Optional.of(r));
        when(runs.updateDecision(anyLong(), anyString())).thenReturn(1);

        // Non-owner / client / signed-out cannot reopen
        r.setDecision(AssistantAssignmentRun.IGNORED);
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "PENDING"), "other"));
        assertThrows(IllegalArgumentException.class, () -> controller.decide(11L, Map.of("decision", "PENDING"), "client"));
        assertThrows(com.checkba.exception.UnauthorizedException.class,
                () -> controller.decide(11L, Map.of("decision", "PENDING"), null));
    }
}
