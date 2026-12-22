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
