// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ChatMessageText;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2604: after the user rejects the AI's tracked change, undoes the AI round, or edits the text by hand,
 * the next turn in the same chat must work from the document as it is now and know which of its edits are gone.
 *
 * <p>Real orchestrator, scripted model, and a scripted editor (get_document_text / list_revisions answer from a
 * mutable document). Turn 1 changes the penalty rate 0.05% → 0.1% as a tracked change; the user then acts on the
 * document; turn 2 asks "违约金是多少". The test reads the last user message the model actually received in turn 2.
 * On master nothing in it says the edit was withdrawn, and the model quoted the 0.1% clause from its own history.
 */
class AgentOrchestratorWithdrawnEditsTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PENALTY_OLD = "第五条 违约责任：乙方逾期交付的，每逾期一日，按合同总价的0.05%支付违约金。";
    private static final String PENALTY_AI = "第五条 违约责任：乙方逾期交付的，每逾期一日，按合同总价的0.1%支付违约金。";
    private static final String PAYMENT = "第三条 付款：甲方应于验收合格后60日内一次性付清全部价款。";
    private static final String PAYMENT_MANUAL = "第三条 付款：甲方应于验收合格后45日内一次性付清全部价款。";

    private ChatModelFactory chatModelFactory;
    private EditorBridgeService bridge;
    private AgentOrchestrator orchestrator;

    /** The open document as the editor would report it: final-text paragraphs plus pending revisions. */
    private volatile List<String> paragraphs;
    private volatile List<Map<String, Object>> revisions;
    /** The open workbook's cell C2 and the open deck's body text (Calc / Impress, no tracked changes). */
    private volatile String rateCell;
    private volatile String slideBody;
    /** Earlier turns as the assembler replays them (between the system prompt and the new user message). */
    private volatile List<ChatMessage> history = List.of();
    /** Stop the run right after the AI's edit (the user presses Stop mid-turn). */
    private volatile String stopAfterEdit;

    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        final List<List<ChatMessage>> seen = new CopyOnWriteArrayList<>();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            seen.add(new ArrayList<>(messages));
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path ledgerDir;

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        SseEmitterService sse = mock(SseEmitterService.class);

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> assembled(inv.getArgument(2)));
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> assembled(inv.getArgument(2)));

        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            // the AI's own edit: 0.05% → 0.1% as a tracked change, applied by the editor
            if ("doc_find_replace".equals(inv.getArgument(0)) && stopWriteUnknown) {
                aiEdit();   // it may have landed; the backend no longer knows
                return new ToolRegistry.ToolResult("{\"error\": \"用户已停止本轮生成\", \"code\": \"EDITOR_RESULT_CANCELLED\", "
                        + "\"outcomeUnknown\": true, \"retryable\": false}", null, false);
            }
            if ("doc_find_replace".equals(inv.getArgument(0))) {
                aiEdit();
                if (stopAfterEdit != null) orchestrator.setCancelled(stopAfterEdit);
            }
            if ("sheet_write_cells".equals(inv.getArgument(0))) rateCell = "0.1%";
            if ("slide_replace_text".equals(inv.getArgument(0))) slideBody = "日违约金比例：0.1%";
            return new ToolRegistry.ToolResult("{\"success\":true}", null, true);
        });

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        bridge = mock(EditorBridgeService.class);
        when(bridge.executeEditorCommand(anyString(), any(), anyInt())).thenAnswer(inv -> editor(inv.getArgument(0)));
        when(bridge.executeEditorCommand(anyString(), any())).thenAnswer(inv -> editor(inv.getArgument(0)));

        AiContextProperties contextProperties = new AiContextProperties();
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), bridge,
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());

        // desktop local mode: each test gets its own on-disk ledger (records survive restarts there)
        orchestrator.setEditLedgerFiles(new EditLedgerFiles(ledgerDir));
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        rateCell = "0.05%";
        slideBody = "日违约金比例：0.05%";
    }

    private List<ChatMessage> assembled(String userPrompt) {
        List<ChatMessage> out = new ArrayList<>();
        out.add(SystemMessage.from("system"));
        out.addAll(history);
        out.add(UserMessage.from(userPrompt));
        return out;
    }

    /** An earlier reply as HistoryReplayShape replays it: prose plus the note naming the tools it ran. */
    private static AiMessage earlierReply(String prose, String tools) {
        return AiMessage.from(prose + "\n\n[Tools run in this earlier reply: " + tools
                + ". Their raw calls and results are not repeated here; call a tool again if you need its result now.]");
    }

    /** The editor cannot be read (another file in front, editor gone). */
    private volatile boolean editorUnreadable;

    /** The file each editor read was aimed at (the bridge sends ToolContext.activeFileId as targetFileId). */
    private final List<Long> readTargets = new CopyOnWriteArrayList<>();
    /** A write the user stopped: the bridge answers with an unknown outcome. */
    private volatile boolean stopWriteUnknown;

    private String editor(String action) throws Exception {
        if ("get_document_text".equals(action) || "list_revisions".equals(action)) {
            var ctx = com.checkba.service.ai.tools.ToolContextHolder.get();
            readTargets.add(ctx == null ? null : ctx.activeFileId());
        }
        if (editorUnreadable && ("get_document_text".equals(action) || "list_revisions".equals(action))) {
            return "{\"error\":\"editor is showing another file\"}";
        }
        if ("get_document_text".equals(action)) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (int i = 0; i < paragraphs.size(); i++) list.add(Map.of("index", i, "text", paragraphs.get(i)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("totalParagraphs", paragraphs.size());
            out.put("paragraphs", list);
            return JSON.writeValueAsString(out);
        }
        if ("sheet_get_overview".equals(action)) {
            return JSON.writeValueAsString(Map.of("success", true, "sheets", List.of(Map.of("index", 0, "name", "付款明细"))));
        }
        if ("sheet_read_range".equals(action)) {
            return JSON.writeValueAsString(Map.of("success", true, "sheet", "付款明细", "range", "A1:C2",
                    "rows", List.of(List.of("项目", "金额", "日违约金比例"), List.of("设备采购合同", 1200000, rateCell))));
        }
        if ("slide_get_overview".equals(action)) {
            return JSON.writeValueAsString(Map.of("success", true, "slideCount", 1));
        }
        if ("slide_get_page".equals(action)) {
            return JSON.writeValueAsString(Map.of("success", true, "shapes", List.of(
                    Map.of("name", "标题 1", "text", "案件汇报"), Map.of("name", "内容 2", "text", slideBody))));
        }
        if ("list_revisions".equals(action)) {
            Map<String, Object> result = new java.util.HashMap<>(Map.of("success", true, "count", revisions.size(), "revisions", revisions));
            if (aiAuthors != null) result.put("aiAuthors", aiAuthors);
            return JSON.writeValueAsString(result);
        }
        return "{\"success\":true}";
    }

    /** The AI names the editor sends with list_revisions; null for an editor that sends none. */
    private List<String> aiAuthors;

    private String aiAuthor = "AI WorkDeck";

    private void aiEdit() {
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_AI);
        revisions = List.of(
                Map.of("index", 0, "type", "Insert", "author", aiAuthor, "text", "0.1"),
                Map.of("index", 1, "type", "Delete", "author", aiAuthor, "text", "0.05"));
    }

    /** One user turn; returns the text of the last user message the model was given on its first call. */
    private String turn(String conversationId, String message, AiMessage... script) {
        return turn(conversationId, "01-设备采购合同.docx", message, script);
    }

    private String turn(String conversationId, String fileName, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        AiAgentController.ContextItem active = new AiAgentController.ContextItem();
        active.setId("42");
        active.setName(fileName);
        active.setFileType(fileName.substring(fileName.lastIndexOf('.') + 1));
        request.setActiveContext(active);
        orchestrator.handleUserMessage(request, 7L);
        List<ChatMessage> first = model.seen.get(0);
        for (int i = first.size() - 1; i >= 0; i--) {
            if (first.get(i) instanceof UserMessage user) return ChatMessageText.of(user);
        }
        return "";
    }

    private void aiChangesThePenaltyRate(String conversationId) {
        turn(conversationId, "把违约金从0.05%改成0.1%，用修订模式",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("1").name("doc_find_replace")
                        .arguments("{\"findText\":\"0.05%\",\"replaceText\":\"0.1%\"}").build())),
                AiMessage.from("<final>已将第五条违约金比例由0.05%修改为0.1%（修订模式）。</final>"));
    }

    private String askPenalty(String conversationId) {
        return turn(conversationId, "违约金是多少", AiMessage.from("<final>按当前合同计算。</final>"));
    }

    @Test
    @DisplayName("用户拒绝了 AI 的修订：下一轮告诉模型这处修改已撤回，并给出现在的条款原文")
    void rejectedEditIsReportedAsWithdrawn() {
        aiChangesThePenaltyRate("conv-reject");
        // the user clicks Reject on the AI's revision
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();

        String prompt = askPenalty("conv-reject");

        assertTrue(prompt.contains("新增「0.1」：已不再待处理"), "the model must be told its edit is resolved:\n" + prompt);
        assertTrue(prompt.contains("新增「0.1」"), prompt);
        assertTrue(prompt.contains("现：「" + PENALTY_OLD + "」"), "the current clause must be quoted:\n" + prompt);
        assertTrue(prompt.contains("不要再当作文档现在的措辞引用"), prompt);
        assertFalse(prompt.contains("仍待处理"), "a rejected edit is not pending:\n" + prompt);
        assertFalse(prompt.contains("撤销本次 AI 修改"), "Reject is not Undo:\n" + prompt);
    }

    @Test
    @DisplayName("AI 的修订按编辑器给的署名认：换了品牌、或文档先前在别的产品里改过，都认得出")
    void aiEditsAreRecognisedByTheNamesTheEditorSends() {
        Map<String, List<String>> expected = Map.of(
                // a renamed build signs with its own AI name
                "{\"aiAuthors\":[\"Acme AI\"],\"revisions\":[{\"author\":\"Acme AI\",\"text\":\"a\"},{\"author\":\"王律师\",\"text\":\"b\"}]}", List.of("a"),
                // the document was edited in the original product, or in two others before
                "{\"aiAuthors\":[\"Acme AI\",\"Solo AI\"],\"revisions\":[{\"author\":\"AI WorkDeck\",\"text\":\"a\"},{\"author\":\"Solo AI\",\"text\":\"b\"}]}", List.of("a", "b"),
                // an editor that sends no names
                "{\"revisions\":[{\"author\":\"AI WorkDeck\",\"text\":\"a\"},{\"author\":\"Acme AI\",\"text\":\"b\"},{\"text\":\"c\"}]}", List.of("a"));
        expected.forEach((raw, texts) -> assertEquals(texts,
                AgentOrchestrator.aiRevisionsOf(raw).stream().map(EditStateLedger.Revision::text).toList(), raw));
    }

    @Test
    @DisplayName("换了品牌的产品：用户拒绝 AI 的修订，下一轮同样告诉模型已撤回")
    void rejectedEditOfARenamedBuildIsReportedAsWithdrawn() {
        aiAuthors = List.of("Acme AI");
        aiAuthor = "Acme AI";
        aiChangesThePenaltyRate("conv-renamed");
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();

        String prompt = askPenalty("conv-renamed");

        assertTrue(prompt.contains("新增「0.1」：已不再待处理"), prompt);
        assertFalse(prompt.contains("仍待处理"), prompt);
    }

    @Test
    @DisplayName("用户撤销了整轮 AI 修改：文档回到修改前，下一轮同样知道这处修改已不在了")
    void undoneRoundIsReportedAsWithdrawn() {
        aiChangesThePenaltyRate("conv-undo");
        // "Undo this AI edit" restores the bytes from before the AI round and reloads the editor
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();

        String prompt = askPenalty("conv-undo");

        assertTrue(prompt.contains("已不再待处理"), prompt);
        assertTrue(prompt.contains("原：「" + PENALTY_AI + "」"), "what the AI left must be shown as the old state:\n" + prompt);
        assertTrue(prompt.contains("现：「" + PENALTY_OLD + "」"), prompt);
    }

    @Test
    @DisplayName("用户手动改了别处：下一轮给出改过的段落，AI 的修订仍待处理")
    void manualEditIsReportedAndPendingRevisionStaysPending() {
        aiChangesThePenaltyRate("conv-manual");
        // the user types 45 over 60 in the payment clause; the AI's revision is untouched
        paragraphs = List.of("设备采购合同", PAYMENT_MANUAL, PENALTY_AI);

        String prompt = askPenalty("conv-manual");

        assertTrue(prompt.contains("原：「" + PAYMENT + "」"), prompt);
        assertTrue(prompt.contains("现：「" + PAYMENT_MANUAL + "」"), prompt);
        assertFalse(prompt.contains("已不再待处理"), "the AI's edit is still pending:\n" + prompt);
    }

    @Test
    @DisplayName("用户接受了修订：下一轮告诉模型这处修改已生效，不再说「尚未接受」")
    void acceptedEditIsReportedAsAccepted() {
        aiChangesThePenaltyRate("conv-accept");
        revisions = List.of();

        String prompt = askPenalty("conv-accept");

        assertTrue(prompt.contains("新增「0.1」：已不再待处理"), prompt);
        assertFalse(prompt.contains("有变化的内容"), "accepting changes no text:\n" + prompt);
    }

    @Test
    @DisplayName("文档没动：下一轮不加任何提醒")
    void untouchedDocumentGetsNoNote() {
        aiChangesThePenaltyRate("conv-same");

        String prompt = askPenalty("conv-same");

        assertFalse(prompt.contains("[系统提醒]"), prompt);
        assertFalse(prompt.contains("[System reminder]"), prompt);
    }

    @Test
    @DisplayName("表格：用户撤销了 AI 改的单元格，下一轮看到单元格的原值与现值")
    void undoneSheetEditIsReported() {
        turn("conv-sheet", "付款明细.xlsx", "把日违约金比例改成0.1%",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("1").name("sheet_write_cells")
                        .arguments("{\"startCell\":\"C2\",\"rowsJson\":\"[[\\\"0.1%\\\"]]\"}").build())),
                AiMessage.from("<final>已改为0.1%。</final>"));
        rateCell = "0.05%";

        String prompt = turn("conv-sheet", "付款明细.xlsx", "违约金是多少", AiMessage.from("<final>…</final>"));

        assertTrue(prompt.contains("原：「付款明细!C2: 0.1%」"), prompt);
        assertTrue(prompt.contains("现：「付款明细!C2: 0.05%」"), prompt);
    }

    @Test
    @DisplayName("演示文稿：用户手改了 AI 改过的文字，下一轮看到现在的文字")
    void manualSlideEditIsReported() {
        turn("conv-slide", "案件汇报.pptx", "把比例改成0.1%",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("1").name("slide_replace_text")
                        .arguments("{\"slideNumber\":1,\"find\":\"0.05%\",\"replace\":\"0.1%\"}").build())),
                AiMessage.from("<final>已改为0.1%。</final>"));
        slideBody = "日违约金比例：0.08%";

        String prompt = turn("conv-slide", "案件汇报.pptx", "违约金是多少", AiMessage.from("<final>…</final>"));

        assertTrue(prompt.contains("内容 2: 日违约金比例：0.1%"), prompt);
        assertTrue(prompt.contains("现：「第 1 页 · 内容 2: 日违约金比例：0.08%」"), prompt);
    }

    @Test
    @DisplayName("重启后接着聊：历史里有 AI 改过文档、没有状态记录 → 提醒先读当前正文，不读编辑器")
    void restartedChatWithEarlierEditsGetsTheNoRecordNote() {
        history = List.of(UserMessage.from("把违约金改成0.1%"),
                earlierReply("已将第五条违约金比例由0.05%修改为0.1%。", "doc_find_text (SUCCESS), doc_find_replace (SUCCESS)"));

        String prompt = askPenalty("conv-restart");

        assertTrue(prompt.contains("没有那之后的文档状态记录"), prompt);
        assertTrue(prompt.contains("以文档当前正文为准"), prompt);
        // one cheap list_revisions read, no full-document read: the rejected edit is not "not yet accepted"
        assertTrue(prompt.contains("文档里现在没有待处理的 AI 修订"), prompt);
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.never())
                .executeEditorCommand(org.mockito.ArgumentMatchers.eq("get_document_text"), any(), anyInt());
    }

    @Test
    @DisplayName("历史里没读过、没改过文档：不加提醒")
    void chatWithoutDocumentToolsGetsNoNote() {
        history = List.of(UserMessage.from("违约金一般怎么约定"),
                earlierReply("一般按日计算。", "law_search (SUCCESS)"));

        String prompt = askPenalty("conv-plain");

        assertFalse(prompt.contains("[系统提醒]"), prompt);
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.never()).executeEditorCommand(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("AI 改完一轮后，下一轮改到一半被停止：不再拿更早那一轮的记录比较，改为提醒先读当前正文")
    void stoppedTurnAfterAnEarlierRecordGetsTheNoRecordNote() {
        aiChangesThePenaltyRate("conv-stop");
        // the user rejects, then asks for the edit again and presses Stop right after the AI wrote
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        stopAfterEdit = "conv-stop";
        turn("conv-stop", "再改一次成0.1%",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("2").name("doc_find_replace")
                        .arguments("{\"findText\":\"0.05%\",\"replaceText\":\"0.1%\"}").build())),
                AiMessage.from("<final>已改。</final>"));
        stopAfterEdit = null;
        // the user rejects again
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        history = List.of(UserMessage.from("再改一次成0.1%"),
                earlierReply("[已中断]", "doc_find_replace (SUCCESS)"));

        String prompt = askPenalty("conv-stop");

        assertTrue(prompt.contains("没有那之后的文档状态记录"), prompt);
        assertTrue(prompt.contains("新增「0.1」：已不再待处理"), "the change resolved before the stopped turn is kept:\n" + prompt);
    }

    @Test
    @DisplayName("撤销整轮经撤销接口告知：恢复了这份文件才说已恢复；只恢复了别的文件就不说")
    void undoNoteNamesOnlyRestoredFiles() {
        aiChangesThePenaltyRate("conv-undo-ok");
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        orchestrator.noteUserUndo(7L, "conv-undo-ok", List.of(42L));
        assertTrue(askPenalty("conv-undo-ok").contains("这份文件已恢复到你上一轮修改之前"));

        aiChangesThePenaltyRate("conv-undo-other");
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        orchestrator.noteUserUndo(7L, "conv-undo-other", List.of(99L));
        String prompt = askPenalty("conv-undo-other");
        assertFalse(prompt.contains("撤销本次 AI 修改"), prompt);
        assertTrue(prompt.contains("已不再待处理"), prompt);
    }

    @Test
    @DisplayName("开头读不到这份文件（前台是别的文件、编辑器不在）：不给比较结果，改为提醒先读当前正文")
    void unreadableEditorFallsBackToTheNoRecordNote() {
        aiChangesThePenaltyRate("conv-unreadable");
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        editorUnreadable = true;
        history = List.of(UserMessage.from("把违约金改成0.1%"),
                earlierReply("已改为0.1%。", "doc_find_replace (SUCCESS)"));

        String prompt = askPenalty("conv-unreadable");

        assertTrue(prompt.contains("没有那之后的文档状态记录"), prompt);
        assertFalse(prompt.contains("有变化的内容"), prompt);
        // the pending list could not be read: say how to tell pending changes from the injected text
        assertTrue(prompt.contains("没有这种标记的地方"), prompt);
    }

    @Test
    @DisplayName("应用退出重开（后端重启）：记录在盘上，下一轮照样比较出「0.1% → 0.05%」，不是只给一句泛泛的提醒")
    void recordSurvivesAnAppRelaunch() {
        aiChangesThePenaltyRate("conv-relaunch");
        // quit and relaunch: a new orchestrator on the same data folder; the user had rejected the change
        setUp();
        history = List.of(UserMessage.from("把违约金改成0.1%"),
                earlierReply("已将第五条违约金比例由0.05%修改为0.1%。", "doc_find_replace (SUCCESS)"));

        String prompt = askPenalty("conv-relaunch");

        assertTrue(prompt.contains("原：「" + PENALTY_AI + "」"), prompt);
        assertTrue(prompt.contains("现：「" + PENALTY_OLD + "」"), prompt);
        assertFalse(prompt.contains("没有那之后的文档状态记录"), prompt);
    }

    @Test
    @DisplayName("收尾与开头的读取都指向这份文件（targetFileId），不复用不知道读的是哪份文件的写后核对结果")
    void everyLedgerReadIsAimedAtTheRecordedFile() {
        readTargets.clear();
        aiChangesThePenaltyRate("conv-target");
        readTargets.remove(0);   // the post-write check's own baseline read before the write (not a ledger read)
        paragraphs = List.of("设备采购合同", PAYMENT, PENALTY_OLD);
        revisions = List.of();
        askPenalty("conv-target");
        assertFalse(readTargets.isEmpty());
        assertTrue(readTargets.stream().allMatch(id -> Long.valueOf(42L).equals(id)), readTargets.toString());
    }

    @Test
    @DisplayName("写到一半被停止、结果未知：不再拿更早一轮的记录比较，改为提醒先读当前正文")
    void stoppedWriteWithUnknownOutcomeDropsTheRecord() {
        aiChangesThePenaltyRate("conv-unknown");
        stopWriteUnknown = true;
        turn("conv-unknown", "再改一次成0.1%",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("3").name("doc_find_replace")
                        .arguments("{\"findText\":\"0.05%\",\"replaceText\":\"0.1%\"}").build())),
                AiMessage.from("<final>已停止。</final>"));
        stopWriteUnknown = false;
        history = List.of(UserMessage.from("再改一次成0.1%"),
                earlierReply("[已中断]", "doc_find_replace (FAILURE)"));

        String prompt = askPenalty("conv-unknown");

        assertTrue(prompt.contains("没有那之后的文档状态记录"), prompt);
        assertFalse(prompt.contains("有变化的内容"), prompt);
    }
}
