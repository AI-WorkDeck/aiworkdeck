// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.ai.AgentMode;
import com.checkba.service.AppLanguageScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class ClaimedToolNudgeTest {

    private static final Predicate<String> TOOLS = Set.of("save_memory", "doc_export_pdf", "write_docx")::contains;

    private static AgentOrchestrator.RunGuard guard() {
        return new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
    }

    @Test
    @DisplayName("零工具轮次、回答点名真实工具（百炼 qwen 实录「我调用了 save_memory」）→ 纠正一次")
    void claimWithoutAnyToolIsNudgedOnce() {
        var g = guard();
        String answer = "<final>已记录您的偏好。</final><walkthrough>我调用了 save_memory 工具保存偏好。</walkthrough>";
        String nudge = AgentOrchestrator.claimedToolNudgeIfNeeded(g, answer, AgentMode.AGENT, TOOLS);
        assertNotNull(nudge);
        assertTrue(nudge.contains("save_memory"), nudge);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, answer, AgentMode.AGENT, TOOLS), "每轮只纠正一次");
    }

    @Test
    @DisplayName("本轮执行过工具 / 问答模式 / 只提到非工具的下划线词 → 不触发")
    void noFalseAlarms() {
        var ran = guard();
        ran.noteToolResult("doc_export_pdf", true);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(ran, "I called doc_export_pdf.", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(), "I called doc_export_pdf.", AgentMode.ASK, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(), "字段 due_date 与 user_id 都有值。", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(), "合同第三条约定 7 日内验收。", AgentMode.AGENT, TOOLS));
        // 回放用例里的真实形态：标签属性、代码块、截断的 tool_code、已发过文字调用纠正
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(),
                "<artifact type=\"save_memory\" name=\"x\">1. a</artifact><final>已生成。</final>", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(),
                "写法如下：\n```\n<tool_code>write_docx(fileName=\"a.docx\")</tool_code>\n```", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(guard(),
                "<tool_code>write_docx(fileName=\"a.docx\", markdownContent=\"# 标", AgentMode.AGENT, TOOLS));
        var nudged = guard();
        nudged.protocolNudged = true;
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(nudged, "I called save_memory.", AgentMode.AGENT, TOOLS));
    }

    private static AgentOrchestrator.RunGuard docGuard(String userMessage) {
        var g = guard();
        g.activeDocKind = "slide";
        g.userMessage = userMessage;
        return g;
    }

    @Test
    @DisplayName("office-tier1：不点名工具的口头完成（「已为第1页添加演讲者备注」）在开着文档、用户要求修改时也纠正一次")
    void plainLanguageEditClaimIsNudged() {
        var g = docGuard("给第1页加演讲者备注：开场先介绍承办律师团队");
        String nudge = AgentOrchestrator.claimedToolNudgeIfNeeded(g, "<final>已为第1页添加演讲者备注。</final>", AgentMode.AGENT, TOOLS);
        assertNotNull(nudge);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, "<final>已为第1页添加演讲者备注。</final>", AgentMode.AGENT, TOOLS), "每轮只纠正一次");
        var en = docGuard("Freeze the first row");
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(en, "I've frozen the header row.", AgentMode.AGENT, TOOLS));
    }

    private static final String[] PAST_QUESTIONS = {"这份合同的违约金是多少？哪些条款已经被删掉？", "对方改了哪些地方？", "哪些条款已删除？"};

    @Test
    @DisplayName("问文件里已有的改动，回答转述修订：不追问，也不附「没有执行任何修改」（dev-board#3140）")
    void reportingRecordedChangesIsNotAnEditClaim() {
        for (String question : PAST_QUESTIONS) {
            for (String answer : new String[]{
                    "- **原条款（已标记删除，尚未接受）**：第三条约定 20%。\n- **新条款（已标记插入，尚未接受）**：第三条拟改为 5%。",
                    "原第三条（按合同总价20%支付违约金）已标记删除但未接受；新插入的第三条也未接受。",
                    "第三条已被删除。", "对方已用修订删除第三条，改成了 5%。", "已删除的条款：第三条。", "违约金已改为 5%，尚未接受。"}) {
                assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard(question), answer, AgentMode.AGENT, TOOLS), question + " / " + answer);
            }
        }
    }

    @Test
    @DisplayName("没改却说自己改了：用户只是在问也照样拦；用户同时要求修改时，转述的说法不能当挡箭牌（dev-board#3140）")
    void falseEditClaimsAreStillCaught() {
        for (String question : PAST_QUESTIONS) {
            for (String lie : new String[]{"已删除第三条。", "我已用修订删除第三条，尚未接受。", "已将第三条标记删除，尚未接受。", "已为您把违约金改为 5%。",
                    "第三条已被我删除。", "已用修订删除第三条。", "对方的修订尚未接受；已删除第三条。", "已删除第三条，对方的修订尚未接受。",
                    "原条款已标记删除，尚未接受。\n我已插入新的第三条。"}) {
                var g = docGuard(question);
                assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, lie, AgentMode.AGENT, TOOLS), question + " / " + lie);
                assertNotNull(AgentOrchestrator.falseClaimNotice(g, lie, TOOLS), question + " / " + lie);
            }
        }
        for (String request : new String[]{"把第三条删掉，再告诉我哪些条款已经被删掉", "把已经改过的第三条删掉", "哪些条款被删掉了？都加回来", "能把第三条删掉吗？"}) {
            assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard(request), "第三条已标记删除，尚未接受。", AgentMode.AGENT, TOOLS), request);
        }
    }

    @Test
    @DisplayName("口头完成的误报边界：没开文档 / 用户只是回顾提问 / 本轮执行过工具 / 问答模式 → 不触发")
    void plainLanguageEditClaimFalseAlarms() {
        var noDoc = guard();
        noDoc.userMessage = "加一条备注";
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(noDoc, "已添加备注。", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard("备注之前有没有？"), "是的，之前已添加过备注。", AgentMode.AGENT, TOOLS));
        var ran = docGuard("冻结首行");
        ran.noteToolResult("sheet_freeze_panes", true);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(ran, "已冻结第 1 行。", AgentMode.AGENT, TOOLS));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard("冻结首行"), "已冻结第 1 行。", AgentMode.ASK, TOOLS));
    }

    @Test
    @DisplayName("纠正一轮后仍零工具、仍宣称完成 → 回答末尾如实补一句没改成；纠正前或执行过工具则不补")
    void honestNoticeAfterRepeatedFalseClaim() {
        var g = docGuard("冻结首行");
        String claim = "<final>已冻结第 1 行（表头行）。</final>";
        assertNull(AgentOrchestrator.falseClaimNotice(g, claim, TOOLS), "还没纠正过");
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, claim, AgentMode.AGENT, TOOLS));
        String notice = AgentOrchestrator.falseClaimNotice(g, claim, TOOLS);
        assertNotNull(notice);
        assertTrue(notice.contains("没有执行") || notice.contains("no change"), notice);
        g.noteToolResult("sheet_freeze_panes", true);
        assertNull(AgentOrchestrator.falseClaimNotice(g, claim, TOOLS), "纠正后真的执行了");
    }

    // dev-board#2136 实录（conv-a7906a7a，B4删段.docx，界面 zh-CN、全局语言为繁体）：用户不让用工具、只读作答，
    // 回答如实描述「第二条已被删除」并说明「未执行任何编辑操作」，却被催调工具、末尾还挂了繁体的「沒有執行任何修改」。
    private static final String READ_ONLY_ASK = "不要调用任何工具。只看本条消息附带的当前文档内容，逐字列出其中所有段落的原文，每段一行，并说明第二条现在的内容。";
    private static final String READ_ONLY_ANSWER = "<final>文档当前共有 3 段：\n1. 第一条 双方同意按本合同履行。\n2. 第二条（修订中：原文已被删除）\n"
            + "3. 第三条 争议提交仲裁。\n第二条现在的内容已被删除，显示为删除修订。本次仅读取，未执行任何编辑操作。</final>";

    @Test
    @DisplayName("dev-board#2136：用户明确不让用工具、只读作答 → 不催调工具，也不补「没改成」的说明")
    void readOnlyAnswerIsNotAFalseClaim() {
        AppLanguageScope.run("zh-TW", () -> {
            var g = docGuard(READ_ONLY_ASK);
            g.activeDocKind = "word";
            assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, READ_ONLY_ANSWER, AgentMode.AGENT, TOOLS, READ_ONLY));
            assertNull(AgentOrchestrator.falseClaimNotice(g, READ_ONLY_ANSWER, TOOLS, READ_ONLY));
            // 「调用」不是修改请求：去掉「不要用工具」这句，只问内容也不触发
            var plain = docGuard("调用一下当前文档内容，说明第二条现在的内容。");
            plain.activeDocKind = "word";
            assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(plain, READ_ONLY_ANSWER, AgentMode.AGENT, TOOLS, READ_ONLY));
            // 「不要用工具」本身就排除了修改：问句里带「delete」也不算要改
            var noTools = docGuard("Don't call any tools. Should we delete clause 2? Just answer from the text.");
            assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(noTools, "Clause 2 has been deleted in the tracked changes.",
                    AgentMode.AGENT, TOOLS, READ_ONLY));
            var withTools = docGuard("Should we delete clause 2?");
            assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(withTools, "Clause 2 has been deleted in the tracked changes.",
                    AgentMode.AGENT, TOOLS, READ_ONLY), "对照：没有「不要用工具」时照旧判");
        });
        // 真要求修改、零工具却声称改了，仍然纠正
        var edit = docGuard("把第二条调整为：争议提交仲裁。");
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(edit, "<final>已将第二条调整为仲裁条款。</final>", AgentMode.AGENT, TOOLS, READ_ONLY));
    }

    @Test
    @DisplayName("「不用新建文件」不是要求改文件：只问金额的回答不催调工具；同一句里真要求改的照旧催")
    void askingNotToCreateAFileIsNotAnEditRequest() {
        String answer = "<final>合计 30,660 元。如实际已部分支付或存在其他减免情形，需据实调整。</final>";
        for (String ask : java.util.List.of("截至2026年12月20日，每个月欠租的违约金是多少，合计多少？直接在对话里回答，不用新建文件。", "违约金是多少？不要另外生成文档。"))
            assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard(ask), answer, AgentMode.AGENT, TOOLS), ask);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard("How much is the late charge? No need to create a new file."),
                "The amount has been updated to include December.", AgentMode.AGENT, TOOLS));
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard("把第三条改成30天，不用新建文件"),
                "<final>已将第三条修改为30天。</final>", AgentMode.AGENT, TOOLS));
    }

    @Test
    @DisplayName("dev-board#2136：「没改成」的说明跟用户本句的语言走（简体问简体答、繁体问繁体答、英文问英文答），不看全局语言")
    void noticeFollowsTheUserLanguage() {
        String claim = "<final>已将第二条删除。</final>";
        java.util.function.Function<String, String> notice = msg -> {
            var g = docGuard(msg);
            assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, claim, AgentMode.AGENT, TOOLS, READ_ONLY));
            return AgentOrchestrator.falseClaimNotice(g, claim, TOOLS, READ_ONLY);
        };
        AppLanguageScope.run("zh-TW", () -> {
            String zh = notice.apply("把第二条删除，这条已经没用了。");
            assertTrue(zh.contains("系统说明") && zh.contains("没有执行任何修改"), zh);
            String en = notice.apply("Delete the second clause.");
            assertTrue(en.contains("System note"), en);
        });
        AppLanguageScope.run("zh-CN", () -> {
            String hant = notice.apply("把第二條改成仲裁條款，這條已經沒用了。");
            assertTrue(hant.contains("系統說明"), hant);
        });
        AppLanguageScope.run("en-US", () -> {
            String zh = notice.apply("把第二条删除。");
            assertTrue(zh.contains("系统说明"), zh);
        });
    }

    private static final Predicate<String> READ_ONLY = Set.of("task_list", "doc_get_document_text")::contains;

    private static AgentOrchestrator.RunGuard chatGuard(String userMessage) {
        var g = guard();
        g.userMessage = userMessage;
        return g;
    }

    @Test
    @DisplayName("dev-board#2105：没开文档、零工具，回答说「已为本项目新增日程事项」→ 纠正一次（通用措辞，不提文档）")
    void scheduleClaimWithoutDocumentIsNudged() {
        var g = chatGuard("再为本项目加一个日程事项：2026-12-18 证人出庭准备会。");
        String answer = "已为本项目新增日程事项「证人出庭准备会」，时间 2026-12-18（周五，全天）。";
        String nudge = AgentOrchestrator.claimedToolNudgeIfNeeded(g, answer, AgentMode.AGENT, TOOLS, READ_ONLY);
        assertNotNull(nudge);
        assertFalse(nudge.contains("文档") || nudge.contains("document"), nudge);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, answer, AgentMode.AGENT, TOOLS, READ_ONLY), "每轮只纠正一次");
        String notice = AgentOrchestrator.falseClaimNotice(g, answer, TOOLS, READ_ONLY);
        assertNotNull(notice, "纠正后仍宣称完成 → 如实补一句");
        assertFalse(notice.contains("文档") || notice.contains("document"), notice);
        var en = chatGuard("Add a deadline for the appeal brief on Dec 16");
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(en,
                "I've added the appeal brief deadline to your calendar for Dec 16.", AgentMode.AGENT, TOOLS, READ_ONLY));
    }

    @Test
    @DisplayName("dev-board#2105：只跑了只读工具（task_list）或写入失败，照样口头宣称新增 → 仍纠正；成功的写入工具 → 不纠正")
    void onlyASuccessfulWriteToolBacksTheClaim() {
        String answer = "已新增事项「证人出庭准备会」（2026-12-18）。";
        var readOnly = chatGuard("加一个事项：2026-12-18 证人出庭准备会");
        readOnly.noteToolResult("task_list", true);
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(readOnly, answer, AgentMode.AGENT, TOOLS, READ_ONLY));
        var failed = chatGuard("加一个事项：2026-12-18 证人出庭准备会");
        failed.noteToolResult("task_create", false);
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(failed, answer, AgentMode.AGENT, TOOLS, READ_ONLY));
        var wrote = chatGuard("加一个事项：2026-12-18 证人出庭准备会");
        wrote.noteToolResult("task_list", true);
        wrote.noteToolResult("task_create", true);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(wrote, answer, AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.falseClaimNotice(wrote, answer, TOOLS, READ_ONLY));
        // 开着文档、先读后口头宣称改好：同样算没改
        var docRead = docGuard("冻结首行");
        docRead.noteToolResult("doc_get_document_text", true);
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docRead, "已冻结第 1 行。", AgentMode.AGENT, TOOLS, READ_ONLY));
    }

    @Test
    @DisplayName("dev-board#2105 误报边界：没开文档时，完成句不点写入对象（「已为你创建以下大纲」）、用户没要求写入、问答模式 → 不触发")
    void noDocumentClaimFalseAlarms() {
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("帮我写一个起诉状大纲"),
                "已为你创建以下大纲：\n1. 当事人\n2. 诉讼请求", AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("这个项目有哪些事项？"),
                "项目里已添加的事项有：整理证据材料（12 月 11 日）。", AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("加一个事项：明天交材料"),
                "已新增事项「交材料」。", AgentMode.ASK, TOOLS, READ_ONLY));
        // lead 2026-12-08：用户提问、回答说「已完成分析」——没有要写入的东西，开不开文档都不触发
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("这个项目的诉讼风险大吗？"),
                "已完成分析：主要风险在于证据不足，建议补充银行流水。", AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(docGuard("这份合同有什么风险？"),
                "已完成分析，主要风险如下：1. 违约金过高；2. 管辖约定不明。", AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("帮我写一段对证人证言的分析"),
                "已完成分析，以下是对证人证言的分析：证人与原告存在利害关系……", AgentMode.AGENT, TOOLS, READ_ONLY));
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("Is the appeal deadline already set?"),
                "I've completed the analysis: the deadline is 15 days after service.", AgentMode.AGENT, TOOLS, READ_ONLY));
        // 完成句在前一句、写入对象在后一句：只看完成句所在句子
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard("把这段改得正式一点"),
                "已改为正式措辞，见下文。需要的话我也可以把它存成文件", AgentMode.AGENT, TOOLS, READ_ONLY));
    }

    @Test
    @DisplayName("dev-board#2105 后续：声称写入写在带只读调用的回合里（收尾只是列表）→ 本轮各回合正文合起来查，照样纠正")
    void claimInAToolRoundIsNudged() {
        var g = chatGuard("再为本项目加一个日程事项：2026-12-18 证人出庭准备会。");
        g.noteToolResult("task_list", true);
        String toolRound = "已为项目创建了事项：\n\n- **证人出庭准备会** — 截止日期 2026年12月18日\n\n该事项已添加到项目日程中。\n";
        String finalList = "您的项目现在共有 2 项事项：整理证据材料、证人出庭准备会。";
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(chatGuard(g.userMessage), finalList, AgentMode.AGENT, TOOLS, READ_ONLY),
                "只看收尾回答：列表里没有完成句（这正是实录漏掉的原因）");
        assertNotNull(AgentOrchestrator.claimedToolNudgeIfNeeded(g, toolRound + finalList, AgentMode.AGENT, TOOLS, READ_ONLY));
        // 工具回合里的「我来创建」是意图不是完成句；真的写成功了也不纠正
        var intent = chatGuard("建一个事项：2026-12-15 提交证据目录");
        intent.noteToolResult("task_create", true);
        assertNull(AgentOrchestrator.claimedToolNudgeIfNeeded(intent,
                "我来为这个项目创建事项。\n已创建事项「提交证据目录」。", AgentMode.AGENT, TOOLS, READ_ONLY));
    }

    @Test
    @DisplayName("dev-board#2105 后续：要列事项、本轮没成功调 task_list → 纠正一次；调过了、不是列清单的请求、问答模式 → 不触发")
    void relistWithoutTaskListIsNudged() {
        var g = chatGuard("现在所有事项按日期列一下");
        String nudge = AgentOrchestrator.relistNudgeIfNeeded(g, AgentMode.AGENT);
        assertNotNull(nudge);
        assertFalse(nudge.contains("task_list"), "不点工具名：" + nudge);
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(g, AgentMode.AGENT), "每轮只纠正一次");
        assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("这个项目现在有哪些事项？"), AgentMode.AGENT));
        assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("List all tasks by date"), AgentMode.AGENT));
        var listed = chatGuard("现在所有事项按日期列一下");
        listed.noteToolResult("task_list", true);
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(listed, AgentMode.AGENT));
        var failed = chatGuard("现在所有事项按日期列一下");
        failed.noteToolResult("task_list", false);
        assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(failed, AgentMode.AGENT), "查询失败不算查过");
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("建一个事项：2026-12-15 提交证据目录"), AgentMode.AGENT));
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("把合同第三条列一下要点"), AgentMode.AGENT));
        // 起草清单不是查现有事项（回放用例 task-list-artifact-saved / subagent-recursion-refused-native）
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("帮我列一个对目标公司做法律尽调的任务清单"), AgentMode.AGENT));
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("调研数据出境合规要求并整理清单，可以拆成子任务做"), AgentMode.AGENT));
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("Make a list of tasks for the due diligence"), AgentMode.AGENT));
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(chatGuard("现在所有事项按日期列一下"), AgentMode.ASK));
    }

    /** dev-board#2588：助理对话查日程用 list_matter_tasks；重查的提示不许让模型丢掉从文件里读到的期限。 */
    @Test
    void anAssistantChatThatReadTheMatterScheduleIsNotAskedAgain() {
        var g = chatGuard("What deadlines are coming up next week?");
        g.noteToolResult("list_matter_tasks", true);
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(g, AgentMode.AGENT));
        for (String language : new String[] {"zh-CN", "en-US"}) {
            String nudge = com.checkba.service.AppLanguageScope.call(language,
                    () -> AgentOrchestrator.relistNudgeIfNeeded(chatGuard("现在所有事项按日期列一下"), AgentMode.AGENT));
            assertFalse(nudge.contains("只按查询结果") || nudge.contains("list only") || nudge.contains("就是没有"), nudge);
            assertTrue(nudge.contains("从文件里读到的日期和期限照样保留") || nudge.contains("keep the dates and deadlines you read in files"), nudge);
        }
    }
}
