// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.eval;

import com.checkba.model.entity.Project;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.assistant.AssistantChatPolicy;
import com.checkba.service.telemetry.MatterClassifierService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/** 助理对话的工具面与收尾（dev-board#2588 S2）：专用工具只在助理对话里有，会改到案件的不在，交办必须指明案件。 */
class AssistantToolOfferingTest {

    private static EvalCase chat(String mode, String capability, String scope, String projectType, String... turns) {
        EvalCase c = new EvalCase();
        c.id = "assistant-chat";
        c.title = c.id;
        c.mode = mode;
        c.clientCapability = capability;
        if ("office".equals(capability)) c.officeHost = "word";
        c.conversationScope = scope;
        c.projectType = projectType;
        c.userInput = "最近几个案子有什么要我留意的";
        for (String text : turns.length == 0 ? new String[]{"<final>ok</final>"} : turns) {
            EvalCase.Turn turn = new EvalCase.Turn();
            turn.text = text;
            c.turns.add(turn);
        }
        return c;
    }

    private static List<String> offered(EvalCase c) {
        EvalHarness.RunResult r = EvalHarness.run(c);
        for (int i = 0; i < r.toolsOfferedPerLlmCall().size(); i++) {
            if (r.toolsOfferedPerLlmCall().get(i)) return r.toolNamesOfferedPerLlmCall().get(i).stream().sorted().toList();
        }
        return List.of();
    }

    /** 助理对话首轮实际下发的全部工具。没有任何编辑器工具：桌面上开着的可能是别的案件的文档。加减任何一个都要回来改这份清单。 */
    private static final List<String> FIRST_ROUND = List.of(
            "ask_user", "assistant_forget", "assistant_remember", "browse_url", "case_search", "create_assignment",
            "dispatch_subtask", "doc_list_project_files", "extract_file_text",
            "get_law_article", "law_search", "list_matter_files", "list_matter_tasks", "list_matters", "list_tools",
            "memory_list", "memory_read", "read_matter_file", "review_files", "search_project_content",
            "search_project_files", "search_web", "todo_write", "use_skill", "write_docx");

    @Test
    void theAssistantChatSurfaceIsPinned() {
        List<String> names = offered(chat("AGENT", null, null, Project.ASSISTANT));
        System.out.println("[assistant-chat] offered " + names.size() + ": " + names);
        assertEquals(FIRST_ROUND, names);
    }

    @Test
    void theOpenDocumentIsOutOfReach() {
        EvalCase c = chat("AGENT", null, null, Project.ASSISTANT,
                "<process name=\"改文档\"><tool_code>doc_find_replace(findText=\"甲\", replaceText=\"乙\")</tool_code></process>", "<final>ok</final>");
        EvalCase.ActiveDocument open = new EvalCase.ActiveDocument();
        open.id = "9001";
        open.name = "李四案合同.docx";
        open.fileType = "docx";
        c.activeDocument = open;
        EvalHarness.RunResult r = EvalHarness.run(c);
        assertTrue(r.dispatches().isEmpty(), "no editor tool runs from an assistant chat, whatever document is open");
        assertTrue(r.checkpointFileIds().isEmpty());
        assertTrue(String.join("\n", r.promptTexts()).contains("助理对话里做不了这一步"));
        for (List<String> names : r.toolNamesOfferedPerLlmCall()) {
            assertTrue(names.stream().noneMatch(n -> n.matches("(?:doc|sheet|slide)_.*") && !n.equals("doc_list_project_files")), names.toString());
        }
    }

    @Test
    void theRememberReminderPointsAtTheAssistantsOwnTool() {
        EvalCase forgot = chat("AGENT", null, null, Project.ASSISTANT, "<final>好的</final>", "<final>好的</final>");
        forgot.userInput = "请记住：客户名称一律用全称";
        assertTrue(String.join("\n", EvalHarness.run(forgot).promptTexts()).contains("本轮尚未调用 assistant_remember"));
        EvalCase saved = chat("AGENT", null, null, Project.ASSISTANT,
                "<process name=\"记一条\"><tool_code>assistant_remember(text=\"客户名称一律用全称\")</tool_code></process>", "<final>记住了</final>");
        saved.userInput = forgot.userInput;
        EvalHarness.RunResult r = EvalHarness.run(saved);
        assertEquals("assistant_remember", r.dispatches().get(0).resolvedName());
        assertFalse(String.join("\n", r.promptTexts()).contains("本轮尚未调用"));
    }

    private static EvalCase saving(String userInput, boolean nativeCall) {
        EvalCase c = chat("AGENT", null, null, Project.ASSISTANT,
                "<process name=\"记一条\"><tool_code>assistant_remember(text=\"催告函已发出\")</tool_code></process>", "<final>草稿写好了</final>");
        c.userInput = userInput;
        if (nativeCall) {
            c.nativeProtocol = true;
            EvalCase.NativeCall call = new EvalCase.NativeCall();
            call.name = "assistant_remember";
            call.arguments.put("text", "催告函已发出");
            c.turns.get(0).text = "";
            c.turns.get(0).toolCalls = List.of(call);
        }
        return c;
    }

    /** 律师只让起草，没让记：不写入，只告诉模型；律师看不到「已记住」，也看不到打勾的一步。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nothingIsRememberedUnlessTheLawyerAsked(boolean nativeCall) {
        EvalHarness.RunResult r = EvalHarness.run(saving("起草一封催告函", nativeCall));
        assertTrue(r.dispatches().isEmpty(), r.dispatches().toString());
        String told = r.promptTexts().get(1);
        assertTrue(told.contains("这条没有存：律师没有要求记住") && told.contains("不要说已经记住") && told.contains("可以到这位助理的「记忆」页自己添加"), told);
        String shown = r.sseEvents() + "\n" + r.lastAssistantMessage().orElse("");
        assertFalse(shown.contains("已记住") || shown.contains("不要说已经记住") || shown.contains("自己添加") || shown.contains("status=\\\"SUCCESS")
                || shown.contains("status=\"SUCCESS"), shown);
        // 原生调用整步不显示；写在正文里的调用已经流出去了，标成没成功
        assertEquals(!nativeCall, shown.contains("FAILURE"), shown);
        assertEquals(!nativeCall, shown.contains("assistant_remember"), shown);
    }

    /** 判定只认中英文：别的语言里要求记住时也不存，模型得直说没有存，并指明在哪里自己写。 */
    @Test
    void aRequestInAnotherLanguageIsNotSavedAndTheModelIsToldToSaySo() {
        EvalHarness.RunResult r = com.checkba.service.AppLanguageScope.call("en-US",
                () -> EvalHarness.run(saving("Bitte merken Sie sich: keine Anglizismen", true)));
        assertTrue(r.dispatches().isEmpty(), r.dispatches().toString());
        String told = r.promptTexts().get(1);
        assertTrue(told.contains("in the language of this chat") && told.contains("add it themselves on this assistant's \"Memory\" tab"), told);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void itIsRememberedWhenTheLawyerAsked(boolean nativeCall) {
        EvalHarness.RunResult r = EvalHarness.run(saving("记住：催告函已发出", nativeCall));
        assertEquals(List.of("assistant_remember"), r.dispatches().stream().map(d -> d.resolvedName()).toList());
        assertFalse(String.join("\n", r.promptTexts()).contains("这条没有存"));
        assertTrue(r.promptTexts().get(1).contains("原样引用这句"));
    }

    /** 存的是律师的原话，模型写的一个字都不存；一条要求只存一次；没说清记什么就不存，让模型去问。 */
    @Test
    void theLawyersOwnWordsAreStoredOncePerRequest() {
        EvalCase both = saving("帮我起草张三案的催告函，另外记住对方财务姓周", true);
        EvalCase.NativeCall second = new EvalCase.NativeCall();
        second.name = "assistant_remember";
        second.arguments.put("text", "张三案的财务姓周");
        both.turns.get(0).toolCalls = List.of(both.turns.get(0).toolCalls.get(0), second);
        EvalHarness.RunResult r = EvalHarness.run(both);
        assertEquals(List.of("{\"text\":\"对方财务姓周\"}"), r.dispatches().stream().map(d -> d.argsJson()).toList());
        assertTrue(r.promptTexts().get(1).contains("已经存好了，不要再存"), r.promptTexts().get(1));

        for (String said : List.of("记住这个", "记住上面的结论", "帮我记住")) {
            EvalHarness.RunResult unclear = EvalHarness.run(saving(said, true));
            assertTrue(unclear.dispatches().isEmpty(), said);
            assertTrue(unclear.promptTexts().get(1).contains("请律师用一句话说出要记住的内容"), unclear.promptTexts().get(1));
        }
    }

    /** 「不用记住」「你记住了吗」不再催模型去存（存了也会被拒）。 */
    @Test
    void theReminderDoesNotAskForWhatTheGateRefuses() {
        for (String said : List.of("不用记住这个，直接起草", "你记住客户的全称了吗？")) {
            EvalCase c = chat("AGENT", null, null, Project.ASSISTANT, "<final>好的</final>", "<final>好的</final>");
            c.userInput = said;
            assertFalse(String.join("\n", EvalHarness.run(c).promptTexts()).contains("本轮尚未调用"), said);
        }
    }

    /** 案件对话的收尾提醒一点没变：长消息后半句的「请记住」照样提醒 save_memory；助理对话才用新的判断。 */
    @Test
    void theReminderInAMatterChatIsUnchanged() {
        String message = "对方的合同条款如下。" + "买方应当按期付款。".repeat(30) + "另外请记住客户都用全称。";
        assertFalse(com.checkba.service.assistant.RememberRequest.asks(message), "the new rule would not count this one");
        EvalCase c = chat("AGENT", null, null, null, "<final>好的</final>", "<final>好的</final>");
        c.userInput = message;
        assertTrue(String.join("\n", EvalHarness.run(c).promptTexts()).contains("本轮尚未调用 save_memory"));
        EvalCase preference = chat("AGENT", null, null, null, "<final>好的</final>");
        preference.userInput = "以后给我的摘要都不要超过一页";
        assertFalse(String.join("\n", EvalHarness.run(preference).promptTexts()).contains("本轮尚未调用"));
    }

    private static final String NOT_SAVED = "这条没有存进记忆。要我长期记住，请说“记住：…”，或在「记忆」页添加。";

    /** 说了记住却没存：如实补一句。存了、没这么说、还等着律师答问题卡、到点运行、案件对话都不补。 */
    @Test
    void anAnswerThatClaimsToRememberIsCorrectedWhenNothingWasSaved() {
        EvalCase claimed = chat("AGENT", null, null, Project.ASSISTANT, "<final>好的，记下了。以后给你的摘要都控制在一页以内。</final>",
                "<final>好的，记下了。以后给你的摘要都控制在一页以内。</final>");
        claimed.userInput = "以后给我的摘要都不要超过一页";
        EvalHarness.RunResult r = EvalHarness.run(claimed);
        assertTrue(r.promptTexts().get(1).contains("本轮尚未调用 assistant_remember"), "a lasting preference gets the reminder round");
        assertTrue(r.lastAssistantMessage().orElse("").endsWith(NOT_SAVED), r.lastAssistantMessage().orElse(""));
        assertTrue(r.sseEvents().toString().contains("这条没有存进记忆"));

        EvalCase refused = saving("起草一封催告函", true);
        refused.turns.get(1).text = "<final>好的，已记下：催告函已发出。</final>";
        assertTrue(EvalHarness.run(refused).lastAssistantMessage().orElse("").endsWith(NOT_SAVED));
        EvalCase saved = saving("记住：催告函已发出", true);
        saved.turns.get(1).text = "<final>好的，已记下：催告函已发出。</final>";
        assertFalse(EvalHarness.run(saved).lastAssistantMessage().orElse("").contains(NOT_SAVED));

        EvalCase card = chat("AGENT", null, null, Project.ASSISTANT,
                "已记住。<process name=\"问\"><tool_code>ask_user(question=\"哪个客户？\", options='[\"张三\",\"李四\"]')</tool_code></process>");
        for (EvalCase quiet : List.of(card, chat("AGENT", null, null, Project.ASSISTANT, "<final>草稿写好了。</final>"),
                chat("ASK", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE, null, "<final>已记住：催告函已发出。</final>"),
                chat("ASK", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE, Project.ASSISTANT, "<final>已记住：催告函已发出。</final>"),
                chat("AGENT", null, null, null, "<final>已记住。</final>"))) {
            assertFalse(EvalHarness.run(quiet).sseEvents().toString().contains("没有存进记忆"), quiet.turns.get(0).text);
        }
    }

    /** 到点运行：哪一种写记忆的工具都不执行，哪怕交办的话里有「记住」；收尾也不跑记忆管线。 */
    @ParameterizedTest
    @ValueSource(strings = {"assistant_remember", "save_memory", "memory_write", "memory_edit", "memory_delete", "update_project_info"})
    void aScheduledRunNeverWritesMemory(String tool) {
        for (String mode : List.of("ASK", "AGENT")) {
            for (String project : new String[]{null, Project.ASSISTANT}) {
                EvalCase c = chat(mode, "none", ConversationIssuanceService.ASSIGNMENT_SCOPE, project,
                        "<process name=\"x\"><tool_code>" + tool + "(text=\"催告函已发出\")</tool_code></process>", "<final>ok</final>");
                c.userInput = "记住：每次都先看日程";
                c.memoryPipeline = mock(MemoryPipelineService.class);
                EvalHarness.RunResult r = EvalHarness.run(c);
                assertTrue(r.dispatches().isEmpty(), mode + project + r.dispatches());
                assertTrue(r.toolNamesOfferedPerLlmCall().stream().noneMatch(n -> n.contains(tool)), mode + project);
                verifyNoInteractions(c.memoryPipeline);
            }
        }
    }

    @Test
    void askAndPlanGetOnlyTheReadingOnes() {
        for (String mode : List.of("ASK", "PLAN")) {
            List<String> names = offered(chat(mode, null, null, Project.ASSISTANT));
            assertTrue(names.containsAll(AssistantChatPolicy.READ_TOOLS), mode + names);
            assertFalse(names.contains("assistant_remember") || names.contains("assistant_forget"), mode + names);
        }
    }

    @Test
    void nowhereElseHasThem() {
        List<EvalCase> others = List.of(
                chat("AGENT", null, null, null), chat("AGENT", "none", null, null), chat("ASK", null, null, null),
                chat("ASK", "none", ConversationIssuanceService.ASSIGNMENT_SCOPE, null),
                chat("AGENT", null, null, Project.SCRATCH), chat("AGENT", null, null, Project.LOOSE_FILES),
                chat("AGENT", "web", null, Project.ASSISTANT),
                chat("AGENT", "web", null, null), chat("AGENT", "office", null, null));
        for (EvalCase c : others) {
            TreeSet<String> hit = new TreeSet<>(offered(c));
            hit.retainAll(AssistantChatPolicy.ONLY_TOOLS);
            assertTrue(hit.isEmpty(), c.mode + "/" + c.clientCapability + "/" + c.conversationScope + "/" + c.projectType + " → " + hit);
        }
    }

    private static final List<String> BUILTIN = List.of("meeting_list", "meeting_get_transcript", "doc_open_file", "doc_find_replace",
            "read_file", "write_file", "move_files", "save_memory", "memory_write", "memory_delete", "run_python");

    /** 别的案件够得着的、会改东西的、插件与 MCP 的：目录里查不到，直接点名也不执行，不出确认卡，不建检查点。 */
    @ParameterizedTest
    @ValueSource(strings = {"desensitize_preview", "desensitize_redact", "meeting_list", "meeting_get_transcript", "doc_open_file",
            "doc_find_replace", "read_file", "write_file", "move_files", "save_memory", "memory_write", "memory_delete", "run_python",
            "lawfirm_management_overview", "project_im_read_messages", "plugin_mcp_x_y", "user_mcp_x_y"})
    void nothingOutsideTheListIsDisclosedOrRun(String tool) {
        EvalCase c = chat("AGENT", null, null, Project.ASSISTANT,
                "<process name=\"目录\"><tool_code>list_tools(names=\"" + tool + "\")</tool_code></process>",
                "<process name=\"调用\"><tool_code>" + tool + "()</tool_code></process>", "<final>ok</final>");
        c.fakeDeclaredReadTools = List.of("desensitize_preview", "project_im_read_messages");
        EvalHarness.RunResult r = EvalHarness.run(c);
        assertTrue(r.dispatches().stream().allMatch(d -> d.resolvedName().equals("list_tools")), r.dispatches().toString());
        assertEquals(3, r.promptTexts().size());
        assertFalse(r.promptTexts().get(1).contains(tool + "("), "the directory does not show its signature: " + r.promptTexts().get(1));
        // 评测注册表里没装插件：插件与 MCP 的名字只会得到「没有这个工具」，真装上时的拒绝见 AssistantChatToolGateTest
        assertTrue(r.promptTexts().get(2).contains(AssistantChatPolicy.refusalFor(tool)) || !BUILTIN.contains(tool), r.promptTexts().get(2));
        assertTrue(r.toolNamesOfferedPerLlmCall().stream().allMatch(names -> FIRST_ROUND.containsAll(names)), r.toolNamesOfferedPerLlmCall().toString());
        assertTrue(r.checkpointFileIds().isEmpty() && !r.sseEvents().toString().contains("awaiting_input"), r.sseEvents().toString());
    }

    /** 案件对话：确认卡写明交给谁，不写案件；工具规格与没有助理功能时逐字相同。 */
    @Test
    void anOrdinaryCardNamesTheAssistantButNotTheMatter() {
        EvalHarness.RunResult r = EvalHarness.run(chat("AGENT", null, null, null, card(BASE)));
        String events = r.sseEvents().toString();
        assertTrue(events.contains("交给：诉讼助理") && !events.contains("案件："), events);
    }

    private static String card(String args) {
        return "<process name=\"设置交办\"><tool_code>create_assignment(" + args + ")</tool_code></process>";
    }

    private static final String BASE = "title=\"新文件摘要\", instruction=\"先出摘要\", triggerType=\"NEW_FILE\"";

    @Test
    void aStandingInstructionNamesItsMatterAndAssistantOnTheCard() {
        EvalHarness.RunResult r = EvalHarness.run(chat("AGENT", null, null, Project.ASSISTANT, card(BASE + ", matterId=21")));
        String events = r.sseEvents().toString();
        assertTrue(events.contains("交给：诉讼助理") && events.contains("案件：张三案"), events);
        assertTrue(r.dispatches().isEmpty(), "nothing runs before the lawyer confirms");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", matterId=99"})
    void withoutAMatterInScopeThereIsNoCard(String matter) {
        EvalHarness.RunResult r = EvalHarness.run(chat("AGENT", null, null, Project.ASSISTANT, card(BASE + matter), "<final>ok</final>"));
        assertFalse(r.sseEvents().toString().contains("交给："), r.sseEvents().toString());
        assertTrue(r.dispatches().isEmpty());
        assertTrue(String.join("\n", r.promptTexts()).contains(matter.isEmpty() ? "还没说清是哪个案件" : "这个案件不在你负责的范围里"));
    }

    @Test
    void theFirstRoundNoteAsksForTheMatterOnlyInAssistantChats() {
        for (String type : new String[]{Project.ASSISTANT, null}) {
            EvalCase c = chat("AGENT", null, null, type);
            c.userInput = AssignmentToolOfferingTest.NEW_FILE_ASK;
            String prompt = String.join("\n", EvalHarness.run(c).promptTexts());
            assertTrue(prompt.contains("这句话可能是交办"), prompt);
            assertEquals(type != null, prompt.contains("先确定是哪个案件"), prompt);
        }
    }

    @Test
    void anAssistantChatWritesNoProjectMemoryAndIsNotClassified() {
        for (String type : new String[]{Project.ASSISTANT, null}) {
            EvalCase c = chat("AGENT", null, null, type);
            c.persistedMessageCount = 1;
            c.memoryPipeline = mock(MemoryPipelineService.class);
            c.matterClassifier = mock(MatterClassifierService.class);
            EvalHarness.run(c);
            int ordinary = type == null ? 1 : 0;
            verify(c.memoryPipeline, times(ordinary)).onConversationTurnCompleted(any(), any(), any(), any(), any(), any());
            verify(c.matterClassifier, times(ordinary)).classifyAsync(any(), any(), anyBoolean(), any());
        }
    }
}
