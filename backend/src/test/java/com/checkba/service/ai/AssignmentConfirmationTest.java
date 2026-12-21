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
        assertEquals("项目有新文件进入时（不区分来源）：先出摘要和风险清单。\n结果存成新文件，不改原文件。\n每月上限\u00A0$5.00，可在交办里修改。", q.question());
        assertEquals("交办", q.header());
        assertEquals(List.of("确认", "取消"), q.options().stream().map(AskUserQuestion.Option::label).toList());
        assertFalse(q.question().contains("机器人"));

        AskUserQuestion qEn = AppLanguageScope.call("en-US", () -> AssignmentConfirmation.question(
                "{\"title\":\"New file summary\",\"instruction\":\"Draft a summary and risk list\",\"triggerType\":\"NEW_FILE\"}", "q1-en", "$5.00"));
        assertEquals("Standing instruction (when any new file enters this project, regardless of sender): Draft a summary and risk list.\n"
                + "Results are saved as new files; your files are not changed.\n"
                + "Monthly cap\u00A0$5.00, editable in Standing Instructions.", qEn.question());
    }

    @Test
    void weeklyQuestionInEnglish() {
        AskUserQuestion q = AppLanguageScope.call("en-US", () -> AssignmentConfirmation.question(
                "{\"title\":\"Weekly digest\",\"instruction\":\"List what changed\",\"triggerType\":\"SCHEDULE\","
                        + "\"frequency\":\"WEEKLY\",\"dayOfWeek\":1,\"timeOfDay\":\"9:00\"}", "q2", "¥30.00"));
        assertEquals("Standing instruction (every Monday at 09:00): List what changed.\n"
                + "Results are saved as new files; your files are not changed.\n"
                + "Monthly cap\u00A0¥30.00, editable in Standing Instructions.", q.question());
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
                .contains("交办支持三种时机"));
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE_APPROACHING\",\"leadDays\":3}"),
                "date approaching without targetDate or sourceTaskId");
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE_APPROACHING\",\"targetDate\":\"2027-01-15\",\"leadDays\":-1}"),
                "negative leadDays");
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE_APPROACHING\",\"targetDate\":\"2027/01/15\",\"leadDays\":3}"),
                "invalid date format");
        assertNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE_APPROACHING\",\"targetDate\":\"2027-01-15\",\"leadDays\":3}"));
        assertNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"NEW_FILE\",\"outputMode\":\"PROPOSE_REVISION\"}"));
        assertNotNull(AssignmentDraft.problemWith("{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"NEW_FILE\",\"outputMode\":\"OVERWRITE\"}"));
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
    void dateApproachingAndProposeRevisionCardsArePlainAndNonDestructive() {
        AskUserQuestion qDate = AssignmentConfirmation.question(
                "{\"title\":\"举证核查\",\"instruction\":\"核查证据并准备清单\",\"triggerType\":\"DATE_APPROACHING\","
                        + "\"targetDate\":\"2027-01-15\",\"leadDays\":3,\"targetLabel\":\"举证期限\"}", "q-date", "$5.00");
        assertEquals("2027 年 1 月 15 日举证期限前 3 天：核查证据并准备清单。\n结果存成新文件，不改原文件。\n每月上限\u00A0$5.00，可在交办里修改。", qDate.question());
        assertFalse(qDate.question().contains("2027-01-15"), "never show raw ISO date");

        AskUserQuestion qRev = AssignmentConfirmation.question(
                "{\"title\":\"合同修订建议\",\"instruction\":\"用修订模式标出违约金和管辖风险条款的修改建议\","
                        + "\"triggerType\":\"NEW_FILE\",\"outputMode\":\"PROPOSE_REVISION\"}", "q-rev", "$5.00");
        assertEquals("项目有新文件进入时（不区分来源）：用修订模式标出违约金和管辖风险条款的修改建议。\n以待审修订建议呈现，经你接受前不改原文件。\n每月上限\u00A0$5.00，可在交办里修改。", qRev.question());

        AskUserQuestion qRevEn = AppLanguageScope.call("en-US", () -> AssignmentConfirmation.question(
                "{\"title\":\"Contract redline\",\"instruction\":\"Propose tracked changes for penalty and jurisdiction clauses\","
                        + "\"triggerType\":\"NEW_FILE\",\"outputMode\":\"PROPOSE_REVISION\"}", "q-rev-en", "$5.00"));
        assertTrue(qRevEn.question().contains("Proposed as pending tracked changes; your files are not changed until you accept."), qRevEn.question());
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
    void theLawyersInstructionIsShownAsWrittenOnTheCard() {
        // no rewriting of the instruction: the card shows it and the lawyer can edit it (复审 F7-2)
        AskUserQuestion q = AssignmentConfirmation.question("{\"title\":\"新文件摘要\",\"instruction\":"
                + "\"先出摘要，再按我的要求核对付款条件并跟进\",\"triggerType\":\"NEW_FILE\"}", "q9", "$5.00");
        assertTrue(q.question().contains("先出摘要，再按我的要求核对付款条件并跟进"), q.question());
    }

    @Test
    void unresolvedSourceTaskOrPastTargetDateRefusedBeforeConfirmationCard() {
        java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 20);
        // 找不到对应项目日程（或该日程无日期）：闸前拒绝，绝不出「前 7 天：…」残缺确认卡
        String missingTaskArgs = "{\"title\":\"开庭清单\",\"instruction\":\"备好材料清单\","
                + "\"triggerType\":\"DATE_APPROACHING\",\"leadDays\":7,\"sourceTaskId\":99999}";
        String problemMissing = AssignmentConfirmation.refusalProblem(missingTaskArgs, id -> null, today);
        assertNotNull(problemMissing);
        assertThrows(IllegalArgumentException.class,
                () -> AssignmentConfirmation.question(missingTaskArgs, "q-missing", "$5.00", id -> null, today));

        com.checkba.model.entity.ProjectTask noDueDate = new com.checkba.model.entity.ProjectTask();
        noDueDate.setId(88L);
        noDueDate.setTitle("待定开庭");
        noDueDate.setDueDate(null);
        assertNotNull(AssignmentConfirmation.refusalProblem(missingTaskArgs, id -> noDueDate, today));
        assertThrows(IllegalArgumentException.class,
                () -> AssignmentConfirmation.question(missingTaskArgs, "q-nodate", "$5.00", id -> noDueDate, today));

        // 目标日期早于今天：闸前拒绝，绝不弹必败确认卡
        String pastArgs = "{\"title\":\"举证核查\",\"instruction\":\"核查证据\","
                + "\"triggerType\":\"DATE_APPROACHING\",\"targetDate\":\"2026-12-01\",\"leadDays\":3}";
        String problemPast = AssignmentConfirmation.refusalProblem(pastArgs, null, today);
        assertNotNull(problemPast);
        assertThrows(IllegalArgumentException.class,
                () -> AssignmentConfirmation.question(pastArgs, "q-past", "$5.00", null, today));
        assertNotNull(AgentOrchestrator.confirmationRefusal("create_assignment", pastArgs));
    }
}
