// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectTask;
import com.checkba.service.task.ProjectTaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * dev-board#1985 (owner: "calendar is meant to be date specified; a placeholder must not be shown on a calendar").
 * QA 2026-12-05: a payment due "3 days after acceptance" was saved on the delivery date as a 占位日期, and
 * deadlines were saved with a guessed year before deadline_compute returned. task_create / task_update now need
 * a date basis that is checked: COMPUTED dates must be ones deadline_compute returned in this conversation,
 * DOCUMENT dates must appear in the quoted sentence, and placeholder wording is refused.
 */
class TaskDateBasisGuardTest {

    private static final String CONV = "conv-1985";
    private ProjectTaskService service;
    private TaskTools tasks;
    private final DeadlineTools deadlines = new DeadlineTools();

    @BeforeEach
    void setUp() {
        ComputedDeadlines.clearForTest();
        service = mock(ProjectTaskService.class);
        Project p = new Project();
        p.setId(1L);
        p.setName("设备采购");
        when(service.resolveProjects(eq(10L), any(), eq(true))).thenReturn(List.of(p));
        when(service.createAiTask(anyLong(), any(), anyLong())).thenAnswer(inv -> {
            ProjectTaskService.TaskDraft d = inv.getArgument(1);
            ProjectTask t = new ProjectTask();
            t.setId(6L);
            t.setProjectId(1L);
            t.setTitle(d.title());
            t.setDueDate(d.dueDate());
            return t;
        });
        ProjectTask existing = new ProjectTask();
        existing.setId(7L);
        existing.setProjectId(1L);
        existing.setTitle("交付");
        existing.setDueDate(LocalDate.of(2027, 3, 1));
        when(service.getTask(7L)).thenReturn(existing);
        when(service.updateTask(eq(7L), anyMap())).thenReturn(existing);
    }

    @AfterEach
    void tearDown() {
        ComputedDeadlines.clearForTest();
    }

    private String create(String title, String dueDate, String notes, String basis, String source) {
        return tasks().task_create(title, dueDate, null, null, "DEADLINE", notes, null, null, null, null,
                "设备采购", basis, source, 1L, 10L, CONV);
    }

    private TaskTools tasks() {
        if (tasks == null) tasks = new TaskTools(service);
        return tasks;
    }

    @Test
    @DisplayName("COMPUTED：deadline_compute 在本会话算出的日期才能落日历")
    void computedDateMustComeFromDeadlineCompute() {
        // 合同签订日 2026-12-01（用户在 ask_user 里给的），交付期 90 日
        deadlines.deadline_compute("2026-12-01", null, 90, "DAY", CONV);
        String ok = create("乙方交付设备截止日", "2027-03-01", null, "COMPUTED", "签订日 2026-12-01 起 90 日");
        assertTrue(ok.startsWith("已在项目"), ok);

        // 实录：结果出来之前猜的年份
        String guessed = create("乙方交付设备截止日", "2026-03-02", null, "COMPUTED", "签订日起 90 日");
        assertTrue(guessed.startsWith("错误") && guessed.contains("deadline_compute"), guessed);
        // 另一个会话算出的日期不算数
        deadlines.deadline_compute("2026-12-01", null, 10, "DAY", "other-conv");
        String foreign = create("x", "2026-12-11", null, "COMPUTED", "签订日起 10 日");
        assertTrue(foreign.startsWith("错误"), foreign);
        verify(service, org.mockito.Mockito.times(1)).createAiTask(anyLong(), any(), anyLong());
    }

    @Test
    @DisplayName("实录：验收日未知时把付款期限放在交付日上「占位」——拒绝，提示问用户或说明未加入")
    void dependentDateOnStandInIsRefused() {
        deadlines.deadline_compute("2026-12-01", null, 90, "DAY", CONV);
        String out = create("甲方付款截止日", "2027-03-01", "验收后3日内付款；验收日未定，暂以交付日为占位日期",
                "COMPUTED", "交付日 2027-03-01");
        assertTrue(out.startsWith("错误") && out.contains("ask_user"), out);
        verify(service, never()).createAiTask(anyLong(), any(), anyLong());
    }

    @Test
    @DisplayName("dateBasis / dateSource 缺失或不认识：不创建")
    void missingBasisIsRefused() {
        for (String[] c : new String[][] {{null, "x"}, {"GUESS", "x"}, {"USER", " "}}) {
            String out = create("开庭", "2026-12-20", null, c[0], c[1]);
            assertTrue(out.startsWith("错误"), out);
        }
        verify(service, never()).createAiTask(anyLong(), any(), anyLong());
    }

    @Test
    @DisplayName("DOCUMENT：摘录里必须写明这个日期（多种写法都认）")
    void documentDateMustBeQuoted() {
        assertTrue(create("开庭", "2026-12-20", null, "DOCUMENT", "定于2026年12月20日上午九时在第三法庭开庭").startsWith("已在项目"));
        assertTrue(create("开庭", "2026-12-20", null, "DOCUMENT", "定于二〇二六年十二月二十日开庭").startsWith("已在项目"));
        assertTrue(create("Hearing", "2026-12-20", null, "DOCUMENT", "The hearing is listed for 20 December 2026.").startsWith("已在项目"));
        String relative = create("付款", "2027-03-04", null, "DOCUMENT", "甲方应于验收合格后3日内付款");
        assertTrue(relative.startsWith("错误") && relative.contains("2027-03-04"), relative);
    }

    @Test
    @DisplayName("USER：用户给的日期照常创建")
    void userDateIsAccepted() {
        assertTrue(create("提交证据目录", "2026-12-14", null, "USER", "改到2026年12月14日上午10点").startsWith("已在项目"));
    }

    @Test
    @DisplayName("task_update 改日期同样要有依据；只改标题不需要")
    void updateNeedsBasisOnlyWhenDateChanges() {
        String noBasis = tasks().task_update(7L, null, "2027-03-02", null, null, null, null, null, null, null, 1L, CONV);
        assertTrue(noBasis.startsWith("错误"), noBasis);
        String guessed = tasks().task_update(7L, null, "2027-03-02", null, null, null, null, null, "COMPUTED", "签订日起 90 日", 1L, CONV);
        assertTrue(guessed.startsWith("错误"), guessed);
        verify(service, never()).updateTask(eq(7L), anyMap());

        String rename = tasks().task_update(7L, "乙方交付设备", null, null, null, null, null, null, null, null, 1L, CONV);
        assertTrue(rename.startsWith("已更新"), rename);
        String placeholder = tasks().task_update(7L, null, null, null, null, null, "付款日暂按交付日占位", null, null, null, 1L, CONV);
        assertTrue(placeholder.startsWith("错误"), placeholder);
    }

    @Test
    @DisplayName("deadline_compute 支持工作日（合同常见「10 个工作日」），跳过周末")
    void workdayUnit() {
        // 2026-12-04 周五起 3 个工作日：12-07 一、12-08 二、12-09 三
        String out = deadlines.deadline_compute("2026-12-04", null, 3, "WORKDAY", CONV);
        assertTrue(out.contains("2026-12-09"), out);
        assertTrue(ComputedDeadlines.wasComputed(CONV, LocalDate.of(2026, 12, 9)));
    }
}
