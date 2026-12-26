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
            "ask_user", "browse_url", "case_search", "create_assignment",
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

    private static EvalHarness.RunResult says(String scope, String projectType, String userInput, String... turns) {
        EvalCase c = chat(scope == null ? "AGENT" : "ASK", scope == null ? null : "none", scope, projectType, turns);
        c.userInput = userInput;
        return EvalHarness.run(c);
    }

    private static final String NOT_SAVED = "这条没有存进记忆。要我长期记住，请用“记住：”开头告诉我，或在「记忆」页添加。";

    /** 以「记住：」开头：程序照原字存，显示一步，告诉模型存了什么；不靠模型调工具。 */
    @Test
    void theFixedFormIsSavedByTheProgram() {
        EvalHarness.RunResult r = says(null, Project.ASSISTANT, "记住：对方财务姓周\n再起草一封催告函", "<final>已记住。函写好了。</final>");
        assertTrue(r.dispatches().isEmpty());
        String shown = r.lastAssistantMessage().orElse("");
        assertTrue(shown.startsWith("<process name=\"记一条\">") && shown.contains("<tool_output status=\"SUCCESS\">已记住：对方财务姓周</tool_output>"), shown);
        assertTrue(r.sseEvents().toString().contains("已记住：对方财务姓周"));
        assertTrue(r.promptTexts().get(0).contains("已按律师的要求存进记忆：「对方财务姓周」。这条要保留"), r.promptTexts().get(0));
        assertFalse(shown.contains(NOT_SAVED), shown);
    }

    /** 别的说法都不存，也不催模型去存。明说要记的，那一句在最前面；只是「以后……」的，回答声称记住了才在末尾补。 */
    @Test
    void anythingElseIsNotSavedAndAFalseClaimIsCorrected() {
        for (String said : List.of("帮我记一下，这个客户只接受邮件沟通", "起草催告函，另外记住：对方财务姓周", "以后摘要都不超过一页", "记住：")) {
            EvalHarness.RunResult r = says(null, Project.ASSISTANT, said, "<final>好的，已记下。</final>");
            String shown = r.lastAssistantMessage().orElse("");
            assertFalse(shown.contains("记一条") || r.promptTexts().get(0).contains("存进记忆：「"), said + shown);
            boolean weak = said.startsWith("以后");
            assertEquals(!weak, shown.startsWith(NOT_SAVED + "\n\n"), said + shown);
            assertEquals(weak, shown.endsWith(NOT_SAVED), said + shown);
            assertTrue(r.sseEvents().toString().contains("这条没有存进记忆"), said);
        }
    }

    /** 走查：「帮我记一下」没有存，回答却说「已按您的要求记住」。律师明说要记，这一句就一定有，而且程序只写一次。 */
    @Test
    void anExplicitRequestThatWasNotStoredIsAlwaysCorrectedOnce() {
        String[][] turns = {{"帮我记一下，客户只接受邮件", "已按您的要求记住：客户仅接受邮件联系，不使用电话、短信、微信等其他方式。"},
                {"帮我记一下，客户只接受邮件", "这条我没法自己存，请在「记忆」页添加。"}, {"记一下：客户只接受邮件", "好的。"},
                {"Please remember that the client only accepts email", "Noted — email only."},
                {"帮我记一下，客户只接受邮件", RC5_ANSWER}};
        for (String[] turn : turns) {
            String shown = says(null, Project.ASSISTANT, turn[0], "<final>" + turn[1] + "</final>").lastAssistantMessage().orElse("");
            assertEquals(2, shown.split(java.util.regex.Pattern.quote(NOT_SAVED), -1).length, turn[0] + " → " + shown);
        }
        String stored = says(null, Project.ASSISTANT, "记住：客户都用全称", "<final>好的。</final>").lastAssistantMessage().orElse("");
        assertTrue(stored.contains("已记住：客户都用全称") && !stored.contains(NOT_SAVED), stored);
        assertFalse(says(null, null, "记一下案由，起草一封催告函", "<final>好的</final>", "<final>好的</final>").sseEvents().toString().contains("没有存进记忆"), "matter chat");
    }

    /** 0.98.0 rc5 Mac 上的真实回答：第一句先说已经记下，那一句到末尾才出现（dev-board#2791）。 */
    private static final String RC5_ANSWER = "好的，已为您记下：客户只接受邮件联系。\n\n不过需要说明，我这边没有写入记忆的工具（这个对话不支持我自己存记忆）。";

    /** 那一句是流里的第一段正文，在请求模型之前就发出；模型被告知这条不存；末尾不再说一遍。 */
    @Test
    void theSentenceComesBeforeTheModelsFirstWord() {
        EvalHarness.RunResult r = says(null, Project.ASSISTANT, "帮我记一下，客户只接受邮件", "<final>" + RC5_ANSWER + "</final>");
        List<String> text = r.sseEvents().stream().filter(e -> e.event().equals("text_delta")).map(EvalHarness.SseEvent::data).toList();
        assertTrue(text.get(0).contains(NOT_SAVED), text.toString());
        assertEquals(1, text.stream().filter(t -> t.contains("没有存进记忆")).count(), text.toString());
        String shown = r.lastAssistantMessage().orElse("");
        assertTrue(shown.startsWith(NOT_SAVED + "\n\n") && shown.indexOf(NOT_SAVED) < shown.indexOf("已为您记下") && !shown.endsWith(NOT_SAVED), shown);
        assertTrue(r.promptTexts().get(0).contains("没有存进你的助理记忆") && r.promptTexts().get(0).contains("不要说已经记下")
                && r.promptTexts().get(0).contains("个人记忆里已有这条"), r.promptTexts().get(0));
        for (String said : List.of("记住：客户只接受邮件", "起草一封催款函，别忘了写付款期限", "以后都用简体")) {
            EvalHarness.RunResult other = says(null, Project.ASSISTANT, said, "<final>好的。</final>");
            assertFalse(other.sseEvents().toString().contains("没有存进记忆") || other.promptTexts().get(0).contains("没有存进你的助理记忆"), said);
        }
    }

    /** 第二档（有记忆类的词、拿不准）：回答自称已存才在末尾说一次，哪怕是在调用工具之前说的；没自称就不说。第三档怎么答都不说。 */
    @Test
    void anUnsureRequestIsCorrectedOnlyWhenTheAnswerClaimsIt() {
        String look = "好的，已记下。<process name=\"看\"><tool_code>list_matters()</tool_code></process>";
        for (String said : List.of("起草一封催款函，别忘了写付款期限", "请注意，客户只接受邮件", "提醒客户别忘了带身份证，写进通知里。")) {
            for (String[] turns : new String[][]{{"<final>好的，已记下。</final>"}, {look, "<final>草稿写好了。</final>"}}) {
                EvalHarness.RunResult r = says(null, Project.ASSISTANT, said, turns);
                String shown = r.lastAssistantMessage().orElse("");
                assertTrue(shown.endsWith(NOT_SAVED), said + shown);
                assertEquals(2, r.sseEvents().toString().split("没有存进记忆", -1).length, said);
            }
            assertFalse(says(null, Project.ASSISTANT, said, "<final>草稿写好了。</final>").sseEvents().toString().contains("没有存进记忆"), said);
        }
        assertFalse(says(null, Project.ASSISTANT, "起草一封催款函", "<final>好的，已记下。</final>").sseEvents().toString().contains("没有存进记忆"));
    }

    @Test
    void theCorrectionStaysOutOfEverythingElse() {
        String claim = "<final>已记住：催告函已发出。</final>", ask = "<process name=\"问\"><tool_code>ask_user(question=\"哪个客户？\", options='[\"张三\",\"李四\"]')</tool_code></process>";
        for (EvalHarness.RunResult r : List.of(
                says(null, Project.ASSISTANT, "起草一封催告函", "<final>草稿写好了。</final>"),
                says(null, Project.ASSISTANT, "起草一封催告函，别忘了写案由", "已记住。" + ask),
                says(null, Project.ASSISTANT, "合同什么时候到期", "<final>已记下您的问题，下面逐条回答。</final>"),
                says(null, Project.ASSISTANT, "你记住了吗？", "<final>记住了，你之前说过客户都用全称。</final>"),
                says(ConversationIssuanceService.ASSIGNMENT_SCOPE, null, "记住：每次先看日程", claim),
                says(ConversationIssuanceService.ASSIGNMENT_SCOPE, Project.ASSISTANT, "记住：每次先看日程", claim),
                says(null, null, "起草一封催告函", claim))) {
            assertFalse(r.sseEvents().toString().contains("没有存进记忆") || r.promptTexts().get(0).contains("存进记忆：「"), r.sseEvents().toString());
        }
    }

    /** 案件对话不变：「记住」照样由 save_memory 存，没存照样提醒。 */
    @Test
    void aMatterChatStillRemindsTheModelToSave() {
        EvalHarness.RunResult r = says(null, null, "记住：客户名称一律用全称", "<final>好的</final>", "<final>好的</final>");
        assertTrue(r.promptTexts().get(1).contains("本轮尚未调用 save_memory"));
        assertFalse(r.sseEvents().toString().contains("已记住："));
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
            "read_file", "write_file", "move_files", "save_memory", "assistant_remember", "assistant_forget", "memory_write", "memory_delete", "run_python");

    /** 别的案件够得着的、会改东西的、插件与 MCP 的：目录里查不到，直接点名也不执行，不出确认卡，不建检查点。 */
    @ParameterizedTest
    @ValueSource(strings = {"desensitize_preview", "desensitize_redact", "meeting_list", "meeting_get_transcript", "doc_open_file",
            "doc_find_replace", "read_file", "write_file", "move_files", "save_memory", "assistant_remember", "assistant_forget", "memory_write", "memory_delete", "run_python",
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
