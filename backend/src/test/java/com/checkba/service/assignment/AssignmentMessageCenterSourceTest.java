// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.messagecenter.MessageCenterSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssignmentMessageCenterSourceTest {

    static final Long USER = 3L;
    AssistantAssignmentRunRepository runs;
    AssistantAssignmentRepository assignments;
    ProjectRepository projects;
    ProjectMemberService members;
    AssignmentMessageCenterSource source;
    Clock clock = Clock.fixed(LocalDateTime.of(2026, 12, 18, 10, 0).atZone(ZoneId.of("UTC")).toInstant(), ZoneId.of("UTC"));

    @BeforeEach
    void setUp() {
        LangText.reset();
        runs = mock(AssistantAssignmentRunRepository.class);
        assignments = mock(AssistantAssignmentRepository.class);
        projects = mock(ProjectRepository.class);
        members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        when(members.hasReadPermission(9L, USER)).thenReturn(false);   // lost access to project 9
        AssignmentService service = new AssignmentService(assignments, runs, members, projects,
                mock(ProjectFileRepository.class), mock(com.checkba.repository.AssistantAssignmentSeenFileRepository.class),
                mock(AssignmentCost.class), clock);
        source = new AssignmentMessageCenterSource(runs, assignments, projects, service, clock);
        AssistantAssignment a = new AssistantAssignment();
        a.setId(1L);
        a.setTitle("新文件摘要");
        a.setUserId(USER);
        a.setProjectId(7L);
        a.setState(AssistantAssignment.ACTIVE);
        when(assignments.findById(1L)).thenReturn(Optional.of(a));
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    AssistantAssignmentRun run(long id, long project, String status, String decision, boolean read) {
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setId(id);
        r.setAssignmentId(1L);
        r.setProjectId(project);
        r.setUserId(USER);
        r.setStatus(status);
        r.setDecision(decision);
        r.setDid("读了 2 份新文件，列出 3 处风险。");
        r.setQueuedAt(LocalDateTime.of(2026, 12, 18, 9, 0));
        r.setFinishedAt(LocalDateTime.of(2026, 12, 18, 9, (int) id));
        r.setReadAt(read ? LocalDateTime.of(2026, 12, 18, 9, 30) : null);
        if (AssistantAssignmentRun.FAILED.equals(status)) {
            r.setFailureCode(AssignmentTexts.NO_BALANCE);
        }
        when(runs.findById(id)).thenReturn(Optional.of(r));
        return r;
    }

    @Test
    void listsOneEntryPerFinishedRunWithStatesAndCounts() {
        AssistantAssignmentRun pending = run(11, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        pending.setTitle("被告答辩状摘要与风险清单");
        AssistantAssignmentRun failed = run(12, 7, AssistantAssignmentRun.FAILED, AssistantAssignmentRun.ACCEPTED, true);
        AssistantAssignmentRun ignored = run(13, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.IGNORED, true);
        AssistantAssignmentRun noAccess = run(14, 9, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(USER), any()))
                .thenReturn(List.of(noAccess, ignored, failed, pending));

        MessageCenterSource.Snapshot s = source.list(USER, 50);

        assertEquals(3, s.items().size(), "the project the user lost access to is left out");
        assertEquals(1, s.unread());
        assertEquals(1, s.pending());
        Map<Long, String> states = new java.util.HashMap<>();
        for (var e : s.items()) states.put(Long.valueOf(e.id()), e.actionState());
        assertEquals(Map.of(11L, "pending", 12L, "done", 13L, "cancelled"), states);
        var first = s.items().stream().filter(e -> e.id().equals("11")).findFirst().orElseThrow();
        assertEquals("被告答辩状摘要与风险清单", first.title(), "the run's own title");
        assertEquals("读了 2 份新文件，列出 3 处风险。", first.body());
        assertEquals(Map.of("kind", "assignment", "projectId", 7L, "recordId", "11",
                "assignmentTitle", "新文件摘要"), first.target());
        var untitled = s.items().stream().filter(e -> e.id().equals("13")).findFirst().orElseThrow();
        assertEquals("新文件摘要", untitled.title(), "falls back to the assignment title");
        var fail = s.items().stream().filter(e -> e.id().equals("12")).findFirst().orElseThrow();
        assertTrue(fail.body().startsWith("账户余额已用完"), fail.body());
    }

    @Test
    void anEntryNamesTheAssistantTheStandingInstructionBelongsTo() {
        com.checkba.service.assistant.AssistantService assistants = mock(com.checkba.service.assistant.AssistantService.class);
        com.checkba.model.entity.UserAssistant owner = new com.checkba.model.entity.UserAssistant();
        owner.setName("诉讼助理");
        when(assistants.findForAssignment(any())).thenReturn(Optional.of(owner));
        ((AssignmentService) org.springframework.test.util.ReflectionTestUtils.getField(source, "service")).setAssistants(assistants);
        AssistantAssignmentRun one = run(11, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        AssistantAssignmentRun two = run(12, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(USER), any())).thenReturn(List.of(two, one));
        for (var e : source.list(USER, 50).items()) assertEquals("诉讼助理", e.target().get("assistantName"));
        verify(assistants, times(1)).findForAssignment(any());
    }

    @Test
    void markReadAndTargetAreOwnerOnly() {
        run(11, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        source.markRead(USER, "11");
        verify(runs).markRead(eq(11L), any());
        assertEquals("assignment", source.target(USER, "11").get("kind"));

        assertThrows(IllegalArgumentException.class, () -> source.markRead(99L, "11"));
        assertThrows(IllegalArgumentException.class, () -> source.target(99L, "11"));
        assertThrows(IllegalArgumentException.class, () -> source.markRead(USER, "abc"));
    }

    @Test
    void failedRunsAreMarkedAsFailuresAndEveryEntryNamesItsTrigger() {
        AssistantAssignmentRun ok = run(21, 7, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING, false);
        ok.setTriggerDetail("{\"files\":[{\"id\":5,\"name\":\"鉴定申请书.docx\"},{\"id\":6,\"name\":\"b.pdf\"},"
                + "{\"id\":8,\"name\":\"c.pdf\"}]}");
        AssistantAssignmentRun bad = run(22, 7, AssistantAssignmentRun.FAILED, AssistantAssignmentRun.PENDING, true);
        bad.setTriggerDetail("{\"files\":[{\"id\":5,\"name\":\"鉴定申请书.docx\"}]}");
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(USER), any())).thenReturn(List.of(bad, ok));

        MessageCenterSource.Snapshot s = source.list(USER, 50);

        var okEntry = s.items().stream().filter(e -> e.id().equals("21")).findFirst().orElseThrow();
        var badEntry = s.items().stream().filter(e -> e.id().equals("22")).findFirst().orElseThrow();
        assertEquals("ASSIGNMENT_REPORT", okEntry.kind());
        assertEquals("ASSIGNMENT_FAILED", badEntry.kind());
        assertEquals("鉴定申请书.docx 等 3 个文件", okEntry.target().get("triggerLabel"));
        assertEquals("鉴定申请书.docx", badEntry.target().get("triggerLabel"));
        assertEquals(2, s.attention(), "unread or pending, each counted once");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "UNREADABLE|质证意见（虚构）.docx|没能读取：质证意见（虚构）.docx|Could not read: 质证意见（虚构）.docx",
            "INTERRUPTED||运行被中断|Run interrupted",
            "NO_BALANCE||账户余额已用完|Account balance has run out",
            "CAP||本月上限已到|Monthly limit reached",
            "CAP_UNCONFIRMED|2|按估算已到本月上限|Monthly limit reached on estimates",
            "MODEL_GONE||所用模型已不可用|The model is no longer available",
            "NOT_SIGNED_IN||需要登录|Sign-in needed",
            "NO_ACCESS||没有这个项目的权限|No access to this matter",
            "NO_OWNER||项目目前没有负责人|This matter has no owner at the moment",
            "COST_UNKNOWN||本月花费暂时算不出|This month's spending is not known yet",
            "TIMEOUT||运行超时，已停止|Timed out and stopped",
            "MODEL_ERROR|上游 502|这次没有完成|This did not finish",
            "EMPTY||这次没有写出结果|No result was written this time",
            "DRAFT_NOT_WRITTEN||草稿没有写成|The draft was not written",
            "SAVE_FAILED||结果没能存成文件|The result could not be saved",
            "START_FAILED||这次没能开始|This could not start",
            "NEEDS_INPUT|要不要也看附件？|AI 助手需要你回答一个问题|The AI Assistant needs your answer",
            "ERROR||这条交办出了问题，已暂停|Something went wrong; paused"})
    @org.junit.jupiter.api.DisplayName("dev-board#2509 G：失败回报的标题说什么没成，交办名字仍在 target.assignmentTitle（来自那一行）")
    void aFailedEntryIsHeadedWithWhatFailed(String code, String detail, String zh, String en) {
        AssistantAssignmentRun bad = run(31, 7, AssistantAssignmentRun.FAILED, AssistantAssignmentRun.PENDING, false);
        bad.setFailureCode(code);
        bad.setFailureMessage(detail);
        bad.setTitle("新文件摘要与风险清单");   // a run title must never head a failed entry
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(USER), any())).thenReturn(List.of(bad));

        var entry = source.list(USER, 50).items().get(0);
        assertEquals(zh, entry.title());
        assertEquals("新文件摘要", entry.target().get("assignmentTitle"));
        assertFalse(entry.title().contains("新文件摘要"), entry.title());
        var english = com.checkba.service.AppLanguageScope.call("en-US", () -> source.list(USER, 50).items().get(0));
        assertEquals(en, english.title());
    }
}
