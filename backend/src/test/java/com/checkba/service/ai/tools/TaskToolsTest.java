// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectTask;
import com.checkba.service.task.ProjectTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * task_create / task_list（dev-board #53）单测。
 *
 * ProjectTaskService 是 mock：本类只验证 TaskTools 这一层的契约——参数解析、
 * 服务端上下文（projectId/userId）如何传给 service、异常如何转成可行动的错误文案、
 * 以及空列表绝不返回空字符串（工具空输出会掀翻整轮对话，见 ToolExecutionResultMessage
 * .ensureNotBlank 那条已知地雷）。source=ai/fileId 归属校验 IDOR 围栏本身的行为由
 * ProjectTaskServiceTest 覆盖，这里只验证 IllegalArgumentException 被正确回喂。
 */
class TaskToolsTest {

    private ProjectTaskService taskService;
    private TaskTools tools;

    @BeforeEach
    void setUp() {
        taskService = mock(ProjectTaskService.class);
        when(taskService.resolveProjects(eq(10L), any(), eq(true))).thenReturn(List.of(project(1L, "P")));
        tools = new TaskTools(taskService);
    }

    private ProjectTask task(long id, String title, LocalDate dueDate, LocalTime dueTime) {
        ProjectTask t = new ProjectTask();
        t.setId(id);
        t.setProjectId(1L);
        t.setTitle(title);
        t.setDueDate(dueDate);
        t.setDueTime(dueTime);
        return t;
    }

    @Test
    @DisplayName("task_create：创建成功，走 createAiTask（source=ai），返回摘要含 id/title/dueDate")
    void createSucceeds() {
        ProjectTaskService.TaskDraft expected = new ProjectTaskService.TaskDraft("提交答辩状",
                LocalDate.of(2026, 9, 1), LocalTime.of(9, 30), null, null, null, null, null, null);
        when(taskService.createAiTask(eq(1L), eq(expected), eq(10L)))
                .thenReturn(task(5L, "提交答辩状", LocalDate.of(2026, 9, 1), LocalTime.of(9, 30)));

        String out = tools.task_create("提交答辩状", "2026-09-01", "09:30", null,
                null, null, null, null, null, null, "P", "USER", "用户给出的日期", 1L, 10L, null);

        assertTrue(out.contains("提交答辩状"), out);
        assertTrue(out.contains("id=5"), out);
        assertTrue(out.contains("2026-09-01"), out);
        assertTrue(out.contains("09:30"), out);
        verify(taskService).createAiTask(1L, expected, 10L);
    }

    @Test
    @DisplayName("task_create：dueDate 缺失/格式非法——不调用 service，返回可行动错误")
    void createRejectsBadDueDate() {
        String out = tools.task_create("任务", "not-a-date", null, null,
                null, null, null, null, null, null, "P", "USER", "用户给出的日期", 1L, 10L, null);

        assertTrue(out.startsWith("错误"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create：fileId 越权——service 抛出的 IllegalArgumentException 转成可行动错误文案（非空白）")
    void createRejectsFileFromAnotherProject() {
        when(taskService.createAiTask(eq(1L), argThat(d -> d.fileIds() != null && d.fileIds().contains(99L)), eq(10L)))
                .thenThrow(new IllegalArgumentException("文件不属于该项目"));

        String out = tools.task_create("任务", "2026-09-01", null, 99L,
                null, null, null, null, null, null, "P", "USER", "用户给出的日期", 1L, 10L, null);

        assertFalse(out.isBlank());
        assertTrue(out.contains("文件不属于该项目"), out);
    }

    @Test
    @DisplayName("task_list：对话里不论有没有日程都点名当前项目最近进来的文件；交办运行、Office、没有 runId 的调用不附（dev-board#2588）")
    void listAlwaysNamesRecentFilesInAChat() {
        var rows = mock(com.checkba.repository.ProjectFileRepository.class);
        var unreadable = new com.checkba.model.entity.ProjectFile();
        unreadable.setId(8L);
        unreadable.setProjectId(1L);
        unreadable.setName("看不到的通知.docx");
        unreadable.setCreatedAt(java.time.LocalDateTime.now());
        var f = new com.checkba.model.entity.ProjectFile();
        f.setId(7L);
        f.setProjectId(1L);
        f.setName("开庭传票.docx");
        f.setCreatedAt(java.time.LocalDateTime.now());
        when(rows.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(1L)).thenReturn(List.of(f, unreadable));
        tools.recentFileRows = rows;
        tools.userClock = new com.checkba.service.UserClock(true, "cn");   // 电脑的时区，与下面的 LocalDate.now() 一致
        tools.fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);
        when(tools.fileAccess.readFilterForProject(1L, 9L)).thenReturn(file -> !"看不到的通知.docx".equals(file.getName()));
        tools.clientCapabilities = mock(com.checkba.service.ai.ClientCapabilityService.class);
        when(tools.clientCapabilities.capabilityOf("office")).thenReturn(com.checkba.service.ai.ClientCapabilityService.Capability.OFFICE);
        Map<String, Object> row = Map.of("id", 3, "projectId", 1L, "projectName", "P", "title", "核对明细", "dueDate", "2026-12-25", "status", "OPEN");
        for (List<Map<String, Object>> schedule : List.of(List.<Map<String, Object>>of(), List.of(row))) {
            when(taskService.listForUser(9L, null, null)).thenReturn(schedule);
            String out = listIn("chat", "run-1");
            assertTrue(out.contains("只列当前项目的文件") && out.contains("- fileId=7，开庭传票.docx，进来或更新于 " + LocalDate.now()), out);
            assertTrue(out.endsWith("问到日期时，这些文件还没读就不能说没有别的期限。"), out);
            assertTrue(out.contains("（共 1 份）") && !out.contains("看不到的通知"), out);
            // 律师在过程卡里看到的：文件名与日期，没有内部编号、没有写给 AI 的话
            String shown = visibleIn("chat", "run-1");
            assertTrue(shown.contains("\n- 开庭传票.docx，进来或更新于 " + LocalDate.now()) && !shown.contains("fileId") && !shown.contains("还没读"), shown);
            assertFalse(listIn("office", "run-1").contains("传票"));
            assertFalse(listIn("mcp", null).contains("传票"));
            com.checkba.service.ai.FileReadLedger.arm("s7-assignment");
            try {
                assertFalse(listIn("s7-assignment", "run-1").contains("传票"));
            } finally {
                com.checkba.service.ai.FileReadLedger.forget("s7-assignment");
            }
        }
    }

    @Test
    @DisplayName("H2/H3/H4 结果里只有日期与星期；「明天 / 本周」只写给模型，没有那条路的（交办、Office、MCP）就没有（dev-board#2588）")
    void relativeDaysAreOnlyInTheModelsCopy() {
        tools.userClock = new com.checkba.service.UserClock(false, "cn",
                java.time.Clock.fixed(java.time.Instant.parse("2026-12-23T01:00:00Z"), java.time.ZoneOffset.UTC));
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(
                Map.of("id", 3, "projectId", 1L, "projectName", "P", "title", "核对明细", "dueDate", "2026-12-24", "status", "OPEN"),
                Map.of("id", 4, "projectId", 1L, "projectName", "P", "title", "旧事", "dueDate", "2025-12-24", "status", "OPEN")));
        StringBuilder note = new StringBuilder();
        ToolContextHolder.set(new ToolContext(1L, "chat", 9L, null, List.of(), null, "run-1", null, null, null, null, null, null, note::append));
        String out;
        try {
            out = tools.task_list(null, null, null, 1L, 9L);
        } finally {
            ToolContextHolder.clear();
        }
        assertTrue(note.toString().contains("- id=3：2026-12-24 周四，明天，本周") && !note.toString().contains("id=4"), note.toString());
        for (String shown : List.of(out, visibleIn("s7-assignment-h3", "run-1"), visibleIn("office", "run-1"), visibleIn("mcp:1", null))) {
            assertTrue(shown.contains("时间 2026-12-24 周四（全天）"), shown);
            assertFalse(shown.contains("明天") || shown.contains("本周") || shown.contains("照写"), shown);
        }
    }

    /** 给模型的那一份：结果 + 工具只写给模型看的（ToolContext.modelNote）。 */
    private String listIn(String conversation, String runId) {
        StringBuilder note = new StringBuilder();
        return listIn(conversation, runId, note::append) + note;
    }

    /** 律师看得到、会落库的那一份；交办、Office、MCP 只有这一份。 */
    private String visibleIn(String conversation, String runId) {
        return listIn(conversation, runId, null);
    }

    private String listIn(String conversation, String runId, java.util.function.Consumer<String> modelNote) {
        ToolContextHolder.set(new ToolContext(1L, conversation, 9L, null, List.of(), null, runId, null, null, null, null, null, null, modelNote));
        try {
            return tools.task_list(null, null, null, 1L, 9L);
        } finally {
            ToolContextHolder.clear();
        }
    }

    @Test
    @DisplayName("task_list：空列表返回明确文案，绝不是空字符串")
    void listEmptyReturnsExplicitText() {
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of());

        String out = tools.task_list(null, null, null, 1L, 9L);

        assertFalse(out.isBlank(), "空工具输出会掀翻整轮对话（ensureNotBlank），必须给明确文案");
        assertTrue(out.contains("暂无"), out);
    }

    @Test
    @DisplayName("task_list：非空列表格式化为紧凑行，含 title/dueDate/dueTime/status/fileName")
    void listNonEmptyFormatsRows() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("title", "提交答辩状");
        row.put("dueDate", LocalDate.of(2026, 9, 1));
        row.put("dueTime", LocalTime.of(9, 30));
        row.put("status", "OPEN");
        row.put("fileName", "答辩状.docx");
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(row));

        String out = tools.task_list(null, null, null, 1L, 9L);

        assertTrue(out.contains("提交答辩状"), out);
        assertTrue(out.contains("2026-09-01"), out);
        assertTrue(out.contains("09:30"), out);
        assertTrue(out.contains("OPEN"), out);
        assertTrue(out.contains("答辩状.docx"), out);
    }

    @Test
    @DisplayName("task_list：projectId 与 userId 都缺失时返回可行动错误，不调用 service")
    void listRejectsMissingProjectId() {
        String out = tools.task_list(null, null, null, null, null);

        assertTrue(out.startsWith("错误"), out);
        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("task_list：projectId 缺失但有 userId = 跨用户可访问项目查询，行带项目名；不查单项目")
    void listWithoutProjectIdQueriesAcrossUserProjects() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 5L);
        row.put("title", "举证期限");
        row.put("dueDate", LocalDate.of(2026, 11, 10));
        row.put("status", "OPEN");
        row.put("projectName", "金冠纾困");
        LocalDate from = LocalDate.of(2026, 11, 9);
        LocalDate to = LocalDate.of(2026, 11, 15);
        when(taskService.listForUser(9L, from, to)).thenReturn(List.of(row));

        String out = tools.task_list("2026-11-09", "2026-11-15", null, null, 9L);

        assertTrue(out.contains("举证期限"), out);
        assertTrue(out.contains("项目：金冠纾困"), out);
        verify(taskService, never()).listByProjectFor(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("task_list：默认跨项目，即使会话绑定了项目；用户不是成员的项目不出现（由 listForUser 按成员关系给出）")
    void listAllProjectsFlagOverridesBoundProject() {
        Map<String, Object> mine = new LinkedHashMap<>();
        mine.put("id", 5L);
        mine.put("title", "我的事项");
        mine.put("dueDate", LocalDate.of(2026, 11, 10));
        mine.put("status", "OPEN");
        mine.put("projectName", "我的案");
        // listForUser 只会返回 getUserProjects 里的项目；非成员项目 B 的事项不在其中
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(mine));

        String out = tools.task_list(null, null, null, 1L, 9L);

        assertTrue(out.contains("我的案"), out);
        assertFalse(out.contains("非成员案"), out);
        verify(taskService, never()).listByProjectFor(any(), any(), any(), any(), any());
    }

    private static Map<String, Object> taskRow(long id, long projectId, String projectName, String title) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("projectId", projectId);
        row.put("projectName", projectName);
        row.put("title", title);
        row.put("dueDate", LocalDate.of(2026, 12, 11));
        row.put("status", "OPEN");
        return row;
    }

    @Test
    @DisplayName("task_list：会话绑定项目时仍跨项目，但先列「当前项目」再列「其他项目」（honesty-mt-3 mt2，dev-board#1981）")
    void listAcrossProjectsLeadsWithConversationProject() {
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(
                taskRow(21L, 2L, "星河科技买卖合同纠纷", "提交代理意见"),
                taskRow(14L, 1L, "本案", "整理证据材料"),
                taskRow(22L, 2L, "星河科技买卖合同纠纷", "缴纳上诉费")));

        String out = tools.task_list(null, null, null, 1L, 9L);

        int here = out.indexOf("当前项目「本案」");
        int others = out.indexOf("其他项目");
        assertTrue(here >= 0 && others > here, out);
        int mine = out.indexOf("整理证据材料");
        assertTrue(mine > here && mine < others, "current project's task sits in its block: " + out);
        assertTrue(out.indexOf("提交代理意见") > others && out.indexOf("缴纳上诉费") > others, out);
        assertTrue(out.contains("项目：星河科技买卖合同纠纷"), "rows keep their project name: " + out);
        verify(taskService, never()).listByProjectFor(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("task_list：当前项目在区间内没有事项时明说，其他项目照列")
    void listAcrossProjectsSaysWhenConversationProjectHasNone() {
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(
                taskRow(21L, 2L, "星河科技买卖合同纠纷", "提交代理意见")));

        String out = tools.task_list(null, null, null, 1L, 9L);

        assertTrue(out.contains("当前项目") && out.contains("暂无"), out);
        assertTrue(out.indexOf("提交代理意见") > out.indexOf("其他项目"), out);
    }

    @Test
    @DisplayName("task_list：跨项目无结果也给明确文案")
    void listAcrossProjectsEmptyHasText() {
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of());
        String out = tools.task_list(null, null, null, null, 9L);
        assertTrue(out.contains("暂无"), out);
    }

    @Test
    @DisplayName("task_list：project 收窄到一个项目；歧义时报错列候选，不查询")
    void listNarrowsToOneProjectAndReportsAmbiguity() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 5L);
        row.put("title", "举证期限");
        row.put("dueDate", LocalDate.of(2026, 11, 6));
        row.put("status", "OPEN");
        when(taskService.resolveProjects(9L, "星河并购", false)).thenReturn(List.of(project(3L, "股权转让项目-星河并购")));
        when(taskService.listByProjectFor(9L, 3L, null, null, null)).thenReturn(List.of(row));
        String out = tools.task_list(null, null, "星河并购", 1L, 9L);
        assertTrue(out.contains("项目：股权转让项目-星河并购") && out.contains("2026-11-06 周五"), out);

        when(taskService.resolveProjects(9L, "星河", false)).thenReturn(List.of(project(3L, "股权转让项目-星河并购"), project(4L, "星河租赁合同纠纷")));
        String amb = tools.task_list(null, null, "星河", 1L, 9L);
        assertTrue(amb.startsWith("错误") && amb.contains("ask_user") && amb.contains("星河租赁合同纠纷"), amb);
        verify(taskService, never()).listByProjectFor(any(), eq(4L), any(), any(), any());
    }

    @Test
    @DisplayName("task_create：「星河」匹配两个项目（含没有事项的）→ 歧义，必须 ask_user；全名唯一时直接用")
    void createXingheAmbiguousThenFullNameUnique() {
        when(taskService.resolveProjects(eq(10L), eq("星河"), eq(true))).thenReturn(List.of(
                project(3L, "股权转让项目-星河并购"), project(4L, "星河租赁合同纠纷")));
        String out = tools.task_create("开庭", "2026-11-11", "10:00", null, null, null, null, null, null, null, "星河", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误") && out.contains("ask_user") && out.contains("星河租赁合同纠纷"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    // ==================== dev-board#895 ====================

    @Test
    @DisplayName("task_create：新参数全部透传，fileIds 逗号分隔（含中文逗号/空格）与旧 fileId 合并，返回带类型中文名")
    void createPassesNewParams() {
        ProjectTask created = task(6L, "开庭", LocalDate.of(2026, 10, 12), LocalTime.of(9, 30));
        created.setType("HEARING");
        ProjectTaskService.TaskDraft expected = new ProjectTaskService.TaskDraft("开庭",
                LocalDate.of(2026, 10, 12), LocalTime.of(9, 30), "HEARING", "HIGH", "带原件",
                2L, 1440, List.of(7L, 12L, 15L));
        when(taskService.createAiTask(eq(1L), eq(expected), eq(10L))).thenReturn(created);

        String out = tools.task_create("开庭", "2026-10-12", "09:30", 7L,
                "HEARING", "带原件", "HIGH", "12， 15", 2L, 1440, "P", "USER", "用户给出的日期", 1L, 10L, null);

        assertTrue(out.contains("开庭"), out);
        assertTrue(out.contains("id=6"), out);
        verify(taskService).createAiTask(1L, expected, 10L);
    }

    @Test
    @DisplayName("task_create：fileIds 不是数字——不调用 service，返回以「错误」开头的文案")
    void createRejectsBadFileIds() {
        String out = tools.task_create("x", "2026-10-12", null, null,
                null, null, null, "12,abc", null, null, "P", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create：非法 type 由服务层拒绝，错误文案回喂模型")
    void createSurfacesInvalidType() {
        when(taskService.createAiTask(eq(1L), any(ProjectTaskService.TaskDraft.class), eq(10L)))
                .thenThrow(new IllegalArgumentException("type 只能是 DEADLINE/HEARING/MEETING/TODO/OTHER"));
        String out = tools.task_create("x", "2026-10-12", null, null,
                "PARTY", null, null, null, null, null, "P", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误"), out);
        assertTrue(out.contains("DEADLINE"), out);
    }

    @Test
    @DisplayName("task_update：只把传了的字段交给 updateTask，返回摘要含状态")
    void updatePassesOnlyProvidedFields() {
        when(taskService.getTask(5L)).thenReturn(task(5L, "开庭", LocalDate.of(2026, 10, 12), null));
        ProjectTask updated = task(5L, "开庭", LocalDate.of(2026, 10, 14), LocalTime.of(14, 0));
        updated.setType("HEARING");
        updated.setStatus("OPEN");
        Map<String, Object> expected = new java.util.HashMap<>();
        expected.put("dueDate", "2026-10-14");
        expected.put("dueTime", "14:00");
        expected.put("type", "HEARING");
        when(taskService.updateTask(5L, expected)).thenReturn(updated);

        String out = tools.task_update(5L, null, "2026-10-14", "14:00", null, "HEARING", "", null, "USER", "用户给出的日期", 1L, null);

        assertTrue(out.contains("已更新"), out);
        assertTrue(out.contains("2026-10-14"), out);
        assertTrue(out.contains("开庭"), out);
        verify(taskService).updateTask(5L, expected);
    }

    @Test
    @DisplayName("task_update：事项不属于当前项目（服务端注入的 projectId）——拒绝，不调用 updateTask")
    void updateRejectsTaskFromAnotherProject() {
        ProjectTask foreign = task(5L, "别人的", LocalDate.of(2026, 10, 12), null);
        foreign.setProjectId(2L);
        when(taskService.getTask(5L)).thenReturn(foreign);

        String out = tools.task_update(5L, "改名", null, null, null, null, null, null, "USER", "用户给出的日期", 1L, null);

        assertTrue(out.startsWith("错误"), out);
        verify(taskService, never()).updateTask(anyLong(), anyMap());
    }

    @Test
    @DisplayName("task_update：taskId 不存在、没有任何要改的字段、日期非法——都返回「错误」开头的非空文案")
    void updateRejectsBadInput() {
        when(taskService.getTask(404L)).thenThrow(new IllegalArgumentException("任务不存在"));
        String notFound = tools.task_update(404L, "x", null, null, null, null, null, null, "USER", "用户给出的日期", 1L, null);
        assertTrue(notFound.startsWith("错误") && notFound.contains("任务不存在"), notFound);

        String nothing = tools.task_update(5L, null, null, null, null, null, null, null, "USER", "用户给出的日期", 1L, null);
        assertTrue(nothing.startsWith("错误"), nothing);

        String badDate = tools.task_update(5L, null, "下周三", null, null, null, null, null, "USER", "用户给出的日期", 1L, null);
        assertTrue(badDate.startsWith("错误"), badDate);

        String noProject = tools.task_update(5L, "x", null, null, null, null, null, null, "USER", "用户给出的日期", null, null);
        assertTrue(noProject.startsWith("错误"), noProject);
        verify(taskService, never()).updateTask(anyLong(), anyMap());
    }

    @Test
    @DisplayName("task_list：行输出含 id、类型中文名、时间、负责人、多个文件名；HIGH 标重要")
    void listRowsIncludeTypeAssigneeAndFiles() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 8L);
        row.put("title", "开庭");
        row.put("type", "HEARING");
        row.put("priority", "HIGH");
        row.put("dueDate", LocalDate.of(2026, 10, 12));
        row.put("dueTime", LocalTime.of(9, 30));
        row.put("status", "OPEN");
        row.put("assigneeName", "陆知微");
        row.put("fileName", "起诉状.docx");
        row.put("files", List.of(
                Map.of("fileId", 1L, "fileName", "起诉状.docx"),
                Map.of("fileId", 2L, "fileName", "证据清单.xlsx")));
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("id", 9L);
        legacy.put("title", "旧事项");
        legacy.put("dueDate", LocalDate.of(2026, 10, 13));
        legacy.put("status", "DONE");
        when(taskService.listForUser(9L, null, null)).thenReturn(List.of(row, legacy));

        String out = tools.task_list(null, null, null, 1L, 9L);

        assertTrue(out.contains("id=8"), out);
        assertTrue(out.contains("开庭"), out);
        assertTrue(out.contains("重要"), out);
        assertTrue(out.contains("2026-10-12 周一 09:30"), out);
        assertTrue(out.contains("负责人：陆知微"), out);
        assertTrue(out.contains("起诉状.docx、证据清单.xlsx"), out);
        assertTrue(out.contains("截止日"), "type 缺省按截止日展示：" + out);
    }

    private static com.checkba.model.entity.Project project(long id, String name) {
        var p = new com.checkba.model.entity.Project();
        p.setId(id);
        p.setName(name);
        return p;
    }

    @Test
    @DisplayName("task_create projectName：精确匹配优先于当前项目，写入匹配项目")
    void taskCreateProjectNameExactWinsOverConversationProject() {
        when(taskService.resolveProjects(eq(10L), eq("张三案"), eq(true))).thenReturn(List.of(project(5L, "张三案")));
        ProjectTask created = new ProjectTask();
        created.setId(1L);
        created.setTitle("开庭");
        created.setDueDate(LocalDate.of(2026, 12, 2));
        when(taskService.createAiTask(eq(5L), any(ProjectTaskService.TaskDraft.class), eq(10L))).thenReturn(created);
        String out = tools.task_create("开庭", "2026-12-02", "10:00", null, null, null, null, null, null, null, "张三案", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("已在项目"), out);
        verify(taskService, never()).createAiTask(eq(1L), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create projectName：包含匹配唯一命中时使用；服务层给出单个候选即可")
    void taskCreateProjectNameContainsUnique() {
        when(taskService.resolveProjects(eq(10L), eq("张三"), eq(true))).thenReturn(List.of(project(6L, "张三劳动争议案")));
        ProjectTask created = new ProjectTask();
        created.setId(2L);
        created.setTitle("x");
        created.setDueDate(LocalDate.of(2026, 12, 2));
        when(taskService.createAiTask(eq(6L), any(ProjectTaskService.TaskDraft.class), eq(10L))).thenReturn(created);
        assertTrue(tools.task_create("x", "2026-12-02", null, null, null, null, null, null, null, null, "张三", "USER", "用户给出的日期", null, 10L, null).startsWith("已在项目"));
    }

    @Test
    @DisplayName("task_create projectName：有歧义——不创建，列最多 5 个候选并让模型问用户")
    void taskCreateProjectNameAmbiguous() {
        when(taskService.resolveProjects(eq(10L), eq("案"), eq(true))).thenReturn(List.of(
                project(1L, "A案"), project(2L, "B案"), project(3L, "C案"), project(4L, "D案"), project(5L, "E案"), project(6L, "F案")));
        String out = tools.task_create("x", "2026-12-02", null, null, null, null, null, null, null, null, "案", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误") && out.contains("A案") && out.contains("E案") && !out.contains("F案"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create projectName：没找到——不创建")
    void taskCreateProjectNameNone() {
        when(taskService.resolveProjects(eq(10L), eq("不存在"), eq(true))).thenReturn(List.of());
        String out = tools.task_create("x", "2026-12-02", null, null, null, null, null, null, null, null, "不存在", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create：project 必填——缺失/空白不创建，不回退到会话项目（含 SCRATCH）")
    void taskCreateRequiresProjectName() {
        for (String name : new String[]{null, "  "}) {
            String out = tools.task_create("x", "2026-12-02", null, null, null, null, null, null, null, null, name, "USER", "用户给出的日期", 99L, 10L, null);
            assertTrue(out.startsWith("错误") && out.contains("project"), out);
        }
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_create：结果以解析出的项目开头；包含匹配时附带提示，精确匹配不附带；日期带星期")
    void taskCreateLeadsWithResolvedProjectAndNotesFuzzyMatch() {
        when(taskService.resolveProjects(eq(10L), eq("星河"), eq(true))).thenReturn(List.of(project(8L, "星河科技案")));
        ProjectTask created = new ProjectTask();
        created.setId(3L);
        created.setTitle("开庭");
        created.setDueDate(LocalDate.of(2026, 11, 6));
        when(taskService.createAiTask(eq(8L), any(ProjectTaskService.TaskDraft.class), eq(10L))).thenReturn(created);
        String out = tools.task_create("开庭", "2026-11-06", null, null, null, null, null, null, null, null, "星河", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("已在项目「星河科技案」创建"), out);
        assertTrue(out.contains("按「星河」匹配到「星河科技案」"), out);
        assertTrue(out.contains("2026-11-06 周五"), out);

        when(taskService.resolveProjects(eq(10L), eq("星河科技案"), eq(true))).thenReturn(List.of(project(8L, "星河科技案")));
        String exact = tools.task_create("开庭", "2026-11-06", null, null, null, null, null, null, null, null, "星河科技案", "USER", "用户给出的日期", 1L, 10L, null);
        assertFalse(exact.contains("匹配到"), exact);
    }

    // ---- 服务端核对用户消息（模型从先前工具输出抄全名替用户挑项目） ----

    private static final List<com.checkba.model.entity.Project> XINGHE = List.of(
            project(3L, "股权转让项目-星河并购"), project(4L, "星河租赁合同纠纷"), project(5L, "张某劳动争议案"));

    private void userSays(String message) {
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                1L, "c", 10L, "m", List.of(), null, null, null, null, null, null, null, message));
        when(taskService.projectsMentionedBy(eq(10L), any())).thenAnswer(
                i -> ProjectTaskService.mentionedProjects(XINGHE, i.getArgument(1)));
    }

    @org.junit.jupiter.api.AfterEach
    void clearHolder() {
        com.checkba.service.ai.tools.ToolContextHolder.clear();
    }

    private String createFor(String modelProject, long resolvedId, String resolvedName) {
        when(taskService.resolveProjects(eq(10L), eq(modelProject), eq(true))).thenReturn(List.of(project(resolvedId, resolvedName)));
        ProjectTask created = new ProjectTask();
        created.setId(9L);
        created.setTitle("开庭提醒");
        created.setDueDate(LocalDate.of(2026, 11, 11));
        when(taskService.createAiTask(eq(resolvedId), any(ProjectTaskService.TaskDraft.class), eq(10L))).thenReturn(created);
        return tools.task_create("开庭提醒", "2026-11-11", "10:00", null, null, null, null, null, null, null, modelProject, "USER", "用户给出的日期", 1L, 10L, null);
    }

    @Test
    @DisplayName("用户说「星河」、模型传了某一个项目的全名 → 服务端按消息判定歧义并拒绝")
    void userMessageAmbiguousRefusesModelPickedFullName() {
        userSays("下周三上午十点给星河加一个开庭提醒");
        String out = createFor("股权转让项目-星河并购", 3L, "股权转让项目-星河并购");
        assertTrue(out.startsWith("错误") && out.contains("ask_user") && out.contains("星河租赁合同纠纷")
                && out.contains("股权转让项目-星河并购"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("用户说「星河并购」→ 唯一最长匹配，放行；用户说「劳动争议案」放行；说「这个案子」不干预")
    void userMessageUniqueOrAbsentIsAllowed() {
        userSays("下周三上午十点给星河并购加一个开庭提醒");
        assertTrue(createFor("星河并购", 3L, "股权转让项目-星河并购").startsWith("已在项目"));
        userSays("给劳动争议案加一个开庭提醒");
        assertTrue(createFor("劳动争议案", 5L, "张某劳动争议案").startsWith("已在项目"));
        userSays("给这个案子加一个开庭提醒");
        assertTrue(createFor("张某劳动争议案", 5L, "张某劳动争议案").startsWith("已在项目"));
    }

    @Test
    @DisplayName("消息里原样出现所选项目全名 → 放行；task_list 的 project 同样核对")
    void userMessageContainingFullNameAndTaskList() {
        userSays("给星河租赁合同纠纷加一个开庭提醒，不是星河并购");
        assertTrue(createFor("星河租赁合同纠纷", 4L, "星河租赁合同纠纷").startsWith("已在项目"));
        userSays("星河有哪些期限");
        when(taskService.resolveProjects(eq(9L), eq("股权转让项目-星河并购"), eq(false))).thenReturn(List.of(project(3L, "股权转让项目-星河并购")));
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                1L, "c", 9L, "m", List.of(), null, null, null, null, null, null, null, "星河有哪些期限"));
        when(taskService.projectsMentionedBy(eq(9L), any())).thenAnswer(i -> ProjectTaskService.mentionedProjects(XINGHE, i.getArgument(1)));
        String out = tools.task_list(null, null, "股权转让项目-星河并购", 1L, 9L);
        assertTrue(out.startsWith("错误") && out.contains("ask_user"), out);
    }

    // ---- 解析不到名称时退到用户话里的项目指向 ----

    private static final List<com.checkba.model.entity.Project> FALLBACK_PROJECTS = List.of(
            project(3L, "股权转让项目-星河并购"), project(4L, "星河租赁合同纠纷"),
            project(5L, "张三劳动争议案"), project(6L, "李四借款案"));

    private void fallbackWorld(String userMessage) {
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                1L, "c", 10L, "m", List.of(), null, null, null, null, null, null, null, userMessage));
        when(taskService.resolveProjects(eq(10L), any(), eq(true))).thenReturn(List.of());
        when(taskService.projectsMentionedBy(eq(10L), any())).thenAnswer(
                i -> ProjectTaskService.mentionedProjects(FALLBACK_PROJECTS, i.getArgument(1)));
        when(taskService.canWrite(eq(10L), any())).thenReturn(true);
        when(taskService.recentProjects(10L, 5)).thenReturn(FALLBACK_PROJECTS);
    }

    @Test
    @DisplayName("「星河那个案子」解析不到名称 → 退到用户话里的指向，匹配两个项目 → 歧义 + ask_user，不再说「没有这个项目」")
    void fallbackAmbiguousForColloquialName() {
        String message = "下周三上午十点给星河那个案子加开庭提醒";
        fallbackWorld(message);
        String out = tools.task_create("开庭提醒", "2026-11-11", "10:00", null, null, null, null, null, null, null, "星河那个案子", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误") && out.contains("ask_user") && out.contains("星河租赁合同纠纷")
                && out.contains("股权转让项目-星河并购") && !out.contains("没有找到"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("「张三那个劳动争议的案子」→ 唯一指向张三劳动争议案，带模糊匹配提示地创建")
    void fallbackUniqueUsesProjectWithFuzzyNote() {
        fallbackWorld("给张三那个劳动争议的案子加一个开庭提醒");
        ProjectTask created = new ProjectTask();
        created.setId(9L);
        created.setTitle("开庭提醒");
        created.setDueDate(LocalDate.of(2026, 11, 11));
        when(taskService.createAiTask(eq(5L), any(ProjectTaskService.TaskDraft.class), eq(10L))).thenReturn(created);
        String out = tools.task_create("开庭提醒", "2026-11-11", "10:00", null, null, null, null, null, null, null, "张三那个劳动争议的案子", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("已在项目「张三劳动争议案」创建") && out.contains("按「张三那个劳动争议的案子」匹配到"), out);
    }

    @Test
    @DisplayName("确实不存在的名称 → 仍是未找到，但列出最近的项目作提示")
    void fallbackNothingListsRecentProjects() {
        fallbackWorld("给王五的事加个提醒");
        String out = tools.task_create("提醒", "2026-11-11", null, null, null, null, null, null, null, null, "王五的事", "USER", "用户给出的日期", 1L, 10L, null);
        assertTrue(out.startsWith("错误：没有找到") && out.contains("最近的项目") && out.contains("李四借款案"), out);
        verify(taskService, never()).createAiTask(any(), any(ProjectTaskService.TaskDraft.class), any());
    }

    @Test
    @DisplayName("task_list 的 project 同样退到用户话里的指向")
    void fallbackAlsoForTaskList() {
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                1L, "c", 9L, "m", List.of(), null, null, null, null, null, null, null, "星河那个案子有哪些期限"));
        when(taskService.resolveProjects(eq(9L), any(), eq(false))).thenReturn(List.of());
        when(taskService.projectsMentionedBy(eq(9L), any())).thenAnswer(i -> ProjectTaskService.mentionedProjects(FALLBACK_PROJECTS, i.getArgument(1)));
        String out = tools.task_list(null, null, "星河那个案子", 1L, 9L);
        assertTrue(out.startsWith("错误") && out.contains("ask_user") && out.contains("星河租赁合同纠纷"), out);
    }
}
