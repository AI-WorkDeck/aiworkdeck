// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ai.tools.AssignmentTools;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assignment.AssignmentDraft;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 交办确认卡（dev-board#2509）：文案、「确认」算批准、create_assignment 过确认闸但不是破坏性工具。 */
class AssignmentConfirmationTest {

    @AfterEach
    void reset() {
        LangText.reset();
    }

    private static String answer(String label) {
        return "<ask_user_answer id=\"q1\">\nQuestion: q\nSelected:\n- " + label + "\n</ask_user_answer>";
    }

    @Test
    void newFileQuestionIsPlainAndStatesWhenWhatAndCap() {
        AskUserQuestion q = AssignmentConfirmation.question(
                "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要和风险清单。\",\"triggerType\":\"NEW_FILE\"}", "q1", "$5.00");
        assertEquals("新文件进入本项目时\n先出摘要和风险清单。\n结果存成新文件，不改原文件。每月最多花 $5.00。", q.question());
        assertEquals("交办", q.header());
        assertEquals(List.of("确认", "取消"), q.options().stream().map(AskUserQuestion.Option::label).toList());
        assertFalse(q.question().contains("机器人"));
    }

    @Test
    void weeklyQuestionInEnglish() {
        AskUserQuestion q = AppLanguageScope.call("en-US", () -> AssignmentConfirmation.question(
                "{\"title\":\"Weekly digest\",\"instruction\":\"List what changed\",\"triggerType\":\"SCHEDULE\","
                        + "\"frequency\":\"WEEKLY\",\"dayOfWeek\":1,\"timeOfDay\":\"9:00\"}", "q2", "¥30.00"));
        assertEquals("Standing instruction: every Monday at 09:00\nList what changed.\n"
                + "Results are saved as new files; your files are not changed. Up to ¥30.00 a month.", q.question());
        assertEquals("Instruction", q.header());
        assertEquals(List.of("Confirm", "Cancel"), q.options().stream().map(AskUserQuestion.Option::label).toList());
    }

    @Test
    void capLabelFollowsTheAccountCurrency() {
        assertEquals("$5.00", AssignmentConfirmation.capLabel(500, "USD"));
        assertEquals("¥30.00", AssignmentConfirmation.capLabel(3000, "CNY"));
    }

    @Test
    void invalidArgumentsAreRejectedBeforeAnyCard() {
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE\"}"));
        assertTrue(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE\"}")
                .contains("按日期临近触发还做不了"));
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"SCHEDULE\","
                + "\"frequency\":\"DAILY\",\"timeOfDay\":\"25:00\"}"));
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"SCHEDULE\","
                + "\"frequency\":\"WEEKLY\",\"timeOfDay\":\"09:00\"}"), "weekly without a day");
        assertNotNull(AssignmentDraft.problemWith("{\"instruction\":\"i\",\"triggerType\":\"NEW_FILE\"}"), "no title");
        assertNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"new_file\"}"));
        assertThrows(IllegalArgumentException.class, () -> AssignmentConfirmation.question(
                "{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE\"}", "q", "$5.00"));
    }

    @Test
    void confirmCountsAsApprovalOnlyAsASingleChoice() {
        assertTrue(DestructiveConfirmation.isApproval(answer("确认")));
        assertTrue(DestructiveConfirmation.isApproval(answer("Confirm")));
        assertTrue(DestructiveConfirmation.isApproval(answer("確認")));
        assertTrue(DestructiveConfirmation.isApproval(answer("执行")), "the destructive card still works");
        assertFalse(DestructiveConfirmation.isApproval(answer("取消")));
        assertFalse(DestructiveConfirmation.isApproval(answer("Cancel")));
        assertFalse(DestructiveConfirmation.isApproval("<ask_user_answer id=\"q1\">\nSelected:\n- 确认\n- 取消\n</ask_user_answer>"));
        assertFalse(DestructiveConfirmation.isApproval("<ask_user_answer id=\"q1\">\nSelected:\n- 确认\nOther: 改成每周\n</ask_user_answer>"));
    }

    @Test
    void createAssignmentRequiresConfirmationWithoutBeingDestructive() {
        AssignmentTools tools = new AssignmentTools(null, null, null, true);
        ToolRegistry registry = new ToolRegistry(List.<AgentToolComponent>of(tools), new PluginService(), new ClientCapabilityService());
        registry.init();
        assertTrue(registry.requiresConfirmation("create_assignment"));
        assertNotEquals(com.checkba.service.ai.tools.ToolMeta.Access.DESTRUCTIVE,
                com.checkba.service.ai.capability.CapabilityCatalog.accessOf("create_assignment",
                        registry.resolve("create_assignment").orElseThrow().meta()));
        assertFalse(registry.isReadOnlyTool("create_assignment"), "never offered in ASK / PLAN");
    }

    @Test
    void toolIsHiddenInAssignmentConversationsAndOutsideLocalMode() {
        assertEquals(java.util.Set.of("create_assignment"), AssignmentTools.hiddenInScope("assignment"));
        assertTrue(AssignmentTools.hiddenInScope(null).isEmpty());
        assertTrue(AssignmentTools.hiddenInScope("litigation-visual").isEmpty());
        assertFalse(new AssignmentTools(null, null, null, false).isAvailable());
        assertTrue(new AssignmentTools(null, null, null, true).isAvailable());
        assertFalse(AgentOrchestrator.ASK_READ_TOOLS.contains("create_assignment"));
    }

    @Test
    void validationErrorsArePlainSentencesWithoutParameterNames() {
        for (String args : new String[] {
                "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"HOURLY\",\"timeOfDay\":\"09:00\"}",
                "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"DATE\"}",
                "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"DAILY\"}",
                "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\",\"timeOfDay\":\"09:00\"}"}) {
            String problem = com.checkba.service.assignment.AssignmentDraft.problemWith(args);
            assertNotNull(problem, args);
            for (String internal : new String[] {"SCHEDULE", "DAILY", "WEEKLY", "NEW_FILE", "triggerType", "frequency", "timeOfDay", "dayOfWeek"}) {
                assertFalse(problem.contains(internal), problem);
            }
        }
        assertEquals("交办目前只支持每天或每周的固定时间，或新文件到达时；每小时等更频繁的安排还做不了。",
                com.checkba.service.assignment.AssignmentDraft.problemWith(
                        "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"HOURLY\",\"timeOfDay\":\"09:00\"}"));
    }

    @Test
    void anAddedFollowUpTheUserDidNotAskForIsDropped() {
        AskUserQuestion q = AssignmentConfirmation.question("{\"title\":\"新文件摘要\",\"instruction\":"
                + "\"先出摘要和风险清单，再按用户指令做进一步处理。\",\"triggerType\":\"NEW_FILE\"}", "q9", "$5.00");
        assertTrue(q.question().contains("\n先出摘要和风险清单。\n"), q.question());
        assertFalse(q.question().contains("进一步处理"), q.question());
        com.checkba.service.assignment.AssignmentDraft d = com.checkba.service.assignment.AssignmentDraft.fromArgsJson(
                "{\"title\":\"t\",\"instruction\":\"Summarise it and list the risks, then handle anything further as instructed.\","
                        + "\"triggerType\":\"NEW_FILE\"}").validate();
        assertEquals("Summarise it and list the risks", d.instruction());
        // a real follow-up the user did ask for stays
        com.checkba.service.assignment.AssignmentDraft keep = com.checkba.service.assignment.AssignmentDraft.fromArgsJson(
                "{\"title\":\"t\",\"instruction\":\"先出摘要，再列出风险清单\",\"triggerType\":\"NEW_FILE\"}").validate();
        assertEquals("先出摘要，再列出风险清单", keep.instruction());
    }
}
