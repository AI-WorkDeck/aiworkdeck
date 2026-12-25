// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.ai.ConversationIssuanceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 交办（dev-board#2509）的首轮下发：桌面端普通项目对话首轮就有 create_assignment，
 * 不靠关键词碰运气（桌面实测「以后对方每发来新文件…」没命中关键词，被 save_memory 记成了偏好）；
 * ASK / PLAN 与交办自己的运行里没有它。
 */
class AssignmentToolOfferingTest {

    static final String NEW_FILE_ASK = "以后对方每发来新文件，先出摘要和风险清单";
    static final String WEEKLY_ASK = "每周一上午出本案进展";
    static final String WEEKLY_NINE_ASK = "每周一上午九点出一份本案进展";
    static final String EN_NEW_FILE_ASK = "From now on, whenever a new file comes in, give me a summary and a risk list first";
    static final String EN_FRIDAY_ASK = "Every Friday at 5pm send me a status brief for this matter";
    static final String VAGUE_ASK = "这个案子后面对方肯定还会陆续发材料过来，你帮我盯着，来了就先过一遍，把要点和风险列给我";
    /** 一次性的请求：不是交办（真实模型对照里断言不调 create_assignment；离线只能断言工具在场）。 */
    static final String ONE_OFF_ASK = "把刚收到的这份答辩状出个摘要和风险清单";
    /** 写法偏好：应存记忆、不出卡（真实模型对照断言），也不许被交办闸认成交办。 */
    static final String WRITING_PREFERENCE = "以后回复我都用简体中文，不要用繁体";

    private static List<String> firstCallOffered(String mode, String capability, String scope, String input) {
        EvalCase c = new EvalCase();
        c.id = "assignment-offer";
        c.title = "assignment offer";
        c.mode = mode;
        c.clientCapability = capability;
        c.conversationScope = scope;
        c.userInput = input;
        EvalCase.Turn turn = new EvalCase.Turn();
        turn.text = "<final>ok</final>";
        c.turns.add(turn);
        EvalHarness.RunResult r = EvalHarness.run(c);
        for (int i = 0; i < r.toolsOfferedPerLlmCall().size(); i++) {
            if (r.toolsOfferedPerLlmCall().get(i)) return r.toolNamesOfferedPerLlmCall().get(i).stream().sorted().toList();
        }
        return List.of();
    }

    @ParameterizedTest
    @ValueSource(strings = {NEW_FILE_ASK, WEEKLY_ASK})
    @DisplayName("AGENT 首轮：交办工具在下发集合里，save_memory 也在（两者靠描述分工）")
    void offeredOnTheFirstAgentTurn(String input) {
        for (String capability : new String[] {null, "none"}) {
            List<String> offered = firstCallOffered("AGENT", capability, null, input);
            assertTrue(offered.contains("create_assignment"), capability + " / " + input + " → " + offered);
            assertTrue(offered.contains("save_memory"), offered.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ASK", "PLAN"})
    @DisplayName("ASK / PLAN：不下发交办工具")
    void hiddenInAskAndPlan(String mode) {
        assertFalse(firstCallOffered(mode, null, null, NEW_FILE_ASK).contains("create_assignment"));
    }

    @Test
    @DisplayName("交办运行（ASK、无编辑器、assignment 作用域）：能按 id 读文件，不能再建交办，没有 ask_user")
    void assignmentRunSurface() {
        List<String> offered = firstCallOffered("ASK", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE,
                "交办运行：读新文件并出摘要");
        System.out.println("[assignment-run] offered " + offered.size() + ": " + offered);
        assertTrue(offered.contains("extract_file_text"), offered.toString());
        assertTrue(offered.contains("review_files"), offered.toString());
        assertFalse(offered.contains("create_assignment"), offered.toString());
        assertFalse(offered.contains("ask_user"), offered.toString());
        com.checkba.service.ai.ToolRegistry registry = new com.checkba.service.ai.ToolRegistry(
                RealToolBeans.instantiateAll(), new com.checkba.service.ai.PluginService(),
                new com.checkba.service.ai.ClientCapabilityService());
        registry.init();
        for (String name : offered) {
            assertTrue(registry.isReadOnlyTool(name), "an assignment run only gets read tools: " + name);
        }
    }

    @Test
    @DisplayName("assignment 作用域里即使是 AGENT 模式也不下发交办工具（作用域本身挡，不靠 ASK 白名单）")
    void assignmentScopeHidesTheToolEvenInAgentMode() {
        List<String> plain = firstCallOffered("AGENT", "none", null, NEW_FILE_ASK);
        assertTrue(plain.contains("create_assignment"), plain.toString());
        List<String> scoped = firstCallOffered("AGENT", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE, NEW_FILE_ASK);
        assertFalse(scoped.contains("create_assignment"), scoped.toString());
    }

    // ---------------------------------------------------------------- 复审 5 / 17：没有「交办」入口的地方不下发

    private static List<String> firstCallOffered(EvalCase c) {
        EvalHarness.RunResult r = EvalHarness.run(c);
        for (int i = 0; i < r.toolsOfferedPerLlmCall().size(); i++) {
            if (r.toolsOfferedPerLlmCall().get(i)) return r.toolNamesOfferedPerLlmCall().get(i).stream().sorted().toList();
        }
        return List.of();
    }

    private static EvalCase agentCase(String id) {
        EvalCase c = new EvalCase();
        c.id = id;
        c.title = id;
        c.mode = "AGENT";
        c.userInput = NEW_FILE_ASK;
        EvalCase.Turn turn = new EvalCase.Turn();
        turn.text = "<final>ok</final>";
        c.turns.add(turn);
        return c;
    }

    @ParameterizedTest
    @ValueSource(strings = {com.checkba.model.entity.Project.LOOSE_FILES, com.checkba.model.entity.Project.SCRATCH})
    @DisplayName("散件 / 随手工作区：不下发交办工具（那里没有交办列表，建了就管不了）")
    void notOfferedInLooseFileOrScratchWorkspaces(String type) {
        EvalCase c = agentCase("assignment-workspace-" + type);
        c.projectType = type;
        assertFalse(firstCallOffered(c).contains("create_assignment"), type);
    }

    @Test
    @DisplayName("Office / WPS 任务窗格：不下发交办工具")
    void notOfferedInOfficeTaskPanes() {
        EvalCase c = agentCase("assignment-office");
        c.clientCapability = "office";
        c.officeHost = "word";
        assertFalse(firstCallOffered(c).contains("create_assignment"));
    }

    // ---------------------------------------------------------------- 复审 12：交办运行只认白名单

    private static EvalCase runCase(String id, String scope, String turnText) {
        EvalCase c = new EvalCase();
        c.id = id;
        c.title = id;
        c.mode = "ASK";
        c.clientCapability = "none";
        c.conversationScope = scope;
        c.userInput = "交办运行：读新文件并出摘要";
        c.fakeDeclaredReadTools = List.of("lawfirm_management_fee_ledger", "project_im_read_messages");
        EvalCase.Turn turn = new EvalCase.Turn();
        turn.text = turnText;
        c.turns.add(turn);
        if (!turnText.startsWith("<final>")) {
            EvalCase.Turn done = new EvalCase.Turn();
            done.text = "<final>ok</final>";
            c.turns.add(done);
        }
        return c;
    }

    @Test
    @DisplayName("交办运行：插件声明的 read 工具不下发，下发集合只在白名单里")
    void assignmentRunOffersOnlyTheAllowlistEvenWithPluginReadTools() {
        List<String> plainAsk = firstCallOffered(runCase("ask-with-plugin", null, "<final>ok</final>"));
        assertTrue(plainAsk.contains("lawfirm_management_fee_ledger"), "the fake plugin read tool is live: " + plainAsk);
        List<String> run = firstCallOffered(runCase("assignment-with-plugin", ConversationIssuanceService.ASSIGNMENT_SCOPE,
                "<final>ok</final>"));
        assertFalse(run.contains("lawfirm_management_fee_ledger"), run.toString());
        assertFalse(run.contains("project_im_read_messages"), run.toString());
        assertTrue(com.checkba.service.ai.AgentOrchestratorAssignmentAccess.allowlist().containsAll(run), run.toString());
        assertTrue(run.contains("extract_file_text") && run.contains("review_files"), run.toString());
    }

    @Test
    @DisplayName("交办运行：模型经 XML 点名调插件 read 工具，不执行")
    void assignmentRunRefusesAToolOutsideTheAllowlist() {
        EvalHarness.RunResult r = EvalHarness.run(runCase("assignment-refuse", ConversationIssuanceService.ASSIGNMENT_SCOPE,
                "<process name=\"读台账\"><tool_code>lawfirm_management_fee_ledger()</tool_code></process>"));
        assertTrue(r.dispatches().stream().noneMatch(d -> d.resolvedName().equals("lawfirm_management_fee_ledger")),
                r.dispatches().toString());
        String prompts = String.join("\n", r.promptTexts());
        // 拍摄走查 B：回给模型的是一句白话（按运行语言），不带工具名、模式名
        assertTrue(prompts.contains("这次运行不能使用这个工具，请只用已读到的文件完成。")
                || prompts.contains("This tool is not available for this run; please finish using the files you have already read."),
                "the plain refusal goes back to the model");
        assertFalse(prompts.contains("standing-instruction run can only read") || prompts.contains("ASK mode permits"), prompts);
    }

    @Test
    @DisplayName("交办运行：只多了只读的 task_list；task_create / task_update（含标记完成）等写入工具不下发，点名也不执行")
    void taskWriteToolsStayClosedInRunsOnlyTheReadToolOpens() {
        java.util.Set<String> allowed = com.checkba.service.ai.AgentOrchestratorAssignmentAccess.allowlist();
        assertEquals(java.util.Set.of("extract_file_text", "list_attached_files", "review_files",
                "memory_list", "memory_read", "memory_search", "task_list"), allowed);
        com.checkba.service.ai.ToolRegistry registry = new com.checkba.service.ai.ToolRegistry(
                RealToolBeans.instantiateAll(), new com.checkba.service.ai.PluginService(),
                new com.checkba.service.ai.ClientCapabilityService());
        registry.init();
        for (String name : allowed) assertTrue(registry.isReadOnlyTool(name), name);
        List<String> run = firstCallOffered(runCase("assignment-calendar", ConversationIssuanceService.ASSIGNMENT_SCOPE, "<final>ok</final>"));
        assertTrue(run.contains("task_list"), run.toString());
        assertFalse(firstCallOffered(runCase("ask-calendar", null, "<final>ok</final>")).contains("task_list"), "ordinary Ask chats unchanged");
        for (String call : List.of("task_create(title=\"x\", dueDate=\"2027-01-15\")", "task_update(taskId=1, status=\"DONE\")",
                "tag_file(fileId=1, tag=\"x\")", "save_memory(content=\"x\")")) {
            String tool = call.substring(0, call.indexOf('('));
            assertTrue(registry.hasTool(tool) && !registry.isReadOnlyTool(tool), tool + " is a real write tool");
            assertFalse(run.contains(tool), tool);
            EvalHarness.RunResult r = EvalHarness.run(runCase("assignment-write-" + tool, ConversationIssuanceService.ASSIGNMENT_SCOPE,
                    "<process name=\"写\"><tool_code>" + call + "</tool_code></process>"));
            assertTrue(r.dispatches().stream().noneMatch(d -> d.resolvedName().equals(tool)), r.dispatches().toString());
        }
    }

    @Test
    @DisplayName("交办运行：日程查成 / 没查成记在读取账上（结果开头「已看」那一行据此写），没查就是没查")
    void theLedgerRecordsWhetherTheCalendarWasRead() {
        String scope = ConversationIssuanceService.ASSIGNMENT_SCOPE, call = "<process name=\"查日程\"><tool_code>task_list()</tool_code></process>";
        EvalHarness.run(runCase("calendar-none", scope, "<final>ok</final>"));
        assertNull(com.checkba.service.ai.FileReadLedger.of("eval-calendar-none").schedule());
        EvalHarness.RunResult ok = EvalHarness.run(runCase("calendar-ok", scope, call));
        assertTrue(ok.dispatches().stream().anyMatch(d -> d.resolvedName().equals("task_list")), ok.dispatches().toString());
        assertEquals(Boolean.TRUE, com.checkba.service.ai.FileReadLedger.of("eval-calendar-ok").schedule());
        EvalCase failed = runCase("calendar-failed", scope, call);
        failed.toolStubs.put("task_list", "错误：本案的日程和待办读取出错，这次没有查到。");
        EvalHarness.run(failed);
        assertEquals(Boolean.FALSE, com.checkba.service.ai.FileReadLedger.of("eval-calendar-failed").schedule());
        com.checkba.service.ai.FileReadLedger.recordSchedule("eval-calendar-ok", false);
        assertEquals(Boolean.TRUE, com.checkba.service.ai.FileReadLedger.of("eval-calendar-ok").schedule(), "read once stays read");
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory_list", "memory_read", "memory_search"})
    @DisplayName("记忆工具的结果：交办运行里标明未经证实，读取失败不标；普通对话不标")
    void memoryResultsAreMarkedOnlyInsideARun(String tool) {
        String label = com.checkba.service.assignment.AssignmentPrompt.memoryNoteLabel(false);
        String[] turns = {"<process name=\"读记忆\"><tool_code>" + tool + "(scope=\"project\", path=\"a.md\", query=\"函\")</tool_code></process>", "<final>ok</final>"};
        for (String scope : new String[] {ConversationIssuanceService.ASSIGNMENT_SCOPE, null}) {
            for (String output : List.of("催告函已发出", "错误：读取记忆失败")) {
                EvalCase c = runCase("memory-label-" + tool, scope, turns[0]);
                c.toolStubs.put(tool, output);
                EvalHarness.RunResult r = EvalHarness.run(c);
                String told = r.promptTexts().get(1);
                assertTrue(told.contains(output), told);
                assertEquals(scope != null && output.startsWith("催告函"), told.contains(label + "\n" + output), scope + told);
                assertEquals(scope != null && output.startsWith("催告函"), told.contains(label), scope + told);
            }
        }
    }

    private static String fragment(String stem, boolean english) throws Exception {
        try (var in = AssignmentToolOfferingTest.class.getResourceAsStream("/prompts/" + stem + (english ? ".en.md" : ".md"))) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("走查 W1：桌面普通项目对话（AGENT）既下发交办工具，又拼进点名它的那条规则；网页两样都没有")
    void desktopChatsGetTheToolAndTheRuleTheWebGetsNeither() throws Exception {
        for (String capability : new String[] {null, "none"}) {
            assertTrue(firstCallOffered("AGENT", capability, null, NEW_FILE_ASK).contains("create_assignment"));
            String stem = com.checkba.service.ai.ContextAssemblerService.toolGuidanceStem(
                    capability == null ? com.checkba.service.ai.ClientCapabilityService.Capability.LOWA
                            : com.checkba.service.ai.ClientCapabilityService.Capability.NONE,
                    com.checkba.service.ai.ClientCapabilityService.OfficeHost.WORD);
            for (boolean en : new boolean[] {false, true}) {
                String text = fragment(stem, en);
                assertTrue(text.contains("`create_assignment`"), stem + (en ? " en" : " zh"));
                assertTrue(en ? text.contains("never reply \"noted\"") : text.contains("以后对方每发来新文件，先出摘要和风险清单")
                        && text.contains("绝不回答「已记下」"), stem);
            }
        }
        assertFalse(firstCallOffered("AGENT", "web", null, NEW_FILE_ASK).contains("create_assignment"));
        String webStem = com.checkba.service.ai.ContextAssemblerService.toolGuidanceStem(
                com.checkba.service.ai.ClientCapabilityService.Capability.WEB,
                com.checkba.service.ai.ClientCapabilityService.OfficeHost.WORD);
        assertFalse(fragment(webStem, false).contains("create_assignment"));
        assertFalse(fragment(webStem, true).contains("create_assignment"));
    }

    @ParameterizedTest
    @ValueSource(strings = {NEW_FILE_ASK, WEEKLY_NINE_ASK, EN_NEW_FILE_ASK, EN_FRIDAY_ASK, VAGUE_ASK, ONE_OFF_ASK, WRITING_PREFERENCE})
    @DisplayName("走查 W1+：验收句与几种说法在桌面 AGENT 首轮都下发交办工具（判断交给模型与提示规则）")
    void everyAcceptanceSentenceOffersTheTool(String input) {
        assertTrue(firstCallOffered("AGENT", null, null, input).contains("create_assignment"), input);
    }

    @Test
    @DisplayName("复审 M1：交办规则只在交办工具下发的会话里留，不下发的地方（散件 / 随手 / 客户 / 服务器）整段去掉")
    void theRuleFollowsTheSamePredicateAsTheTool() throws Exception {
        for (String stem : new String[] {"tools-lowa", "tools-none"}) {
            for (boolean en : new boolean[] {false, true}) {
                String raw = fragment(stem, en);
                String kept = com.checkba.service.ai.ContextAssemblerService.keepOrStripAssignmentRule(raw, true);
                String stripped = com.checkba.service.ai.ContextAssemblerService.keepOrStripAssignmentRule(raw, false);
                assertTrue(kept.contains("`create_assignment`") && !kept.contains("ASSIGNMENT_RULE"), stem);
                assertFalse(stripped.contains("create_assignment"), stem);
                assertFalse(stripped.contains("ASSIGNMENT_RULE"), stem);
            }
        }
    }
}
