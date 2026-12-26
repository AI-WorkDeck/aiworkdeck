// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.ai.AgentMode;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * dev-board#2531：用户说「先不要改文件」，模型仍把审阅结论写成 28 处修订；随后「恢复文档快照」确认后报失败。
 * dev-board#2532：同一句里的「期限……，列出」被当成「列事项」，答复后又追了一段「没有查询事项的工具」。
 */
class AgentOrchestratorNoEditTurnTest {

    /** 拍摄实录原句（非诉第 08 集）。 */
    static final String EP08 = "请对照《01-许可要点（客户确认）》审阅这份协议的许可范围、地域、期限和分许可条款，"
            + "列出与要点不一致的地方和对被许可方不利的风险，写明条号。先不要改文件。";

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String WRITE = "doc_find_replace";
    private static final String READ = "doc_get_document_text";

    private ChatModelFactory chatModelFactory;
    private ToolRegistry toolRegistry;
    private DocumentCheckpointService checkpoints;
    private AgentOrchestrator orchestrator;
    private XmlToolCallParser parser;
    private ProjectAiMessageService messageService;
    private ContextAssemblerService assembler;
    private SkillRouter skillRouter;
    private SseEmitterService sse;
    private List<String> sseEvents;
    private List<String> sseData;

    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        final List<List<String>> offered = new CopyOnWriteArrayList<>();
        volatile List<ChatMessage> lastMessages = List.of();

        ScriptModel(List<AiMessage> script) { this.script = script; }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            lastMessages = new ArrayList<>(messages);
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            offered.add(tools.stream().map(ToolSpecification::name).toList());
            generate(messages, handler);
        }
    }

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        sseEvents = new CopyOnWriteArrayList<>();
        sseData = new CopyOnWriteArrayList<>();
        sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("u"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name(READ).description("read").build(),
                ToolSpecification.builder().name(WRITE).description("write").build()));
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.isReadOnlyTool(READ)).thenReturn(true);
        when(toolRegistry.changesExistingFiles(WRITE)).thenReturn(true);
        when(toolRegistry.changesExistingFiles("doc_restore_checkpoint")).thenReturn(true);
        when(toolRegistry.hasTool(anyString())).thenReturn(true);
        when(toolRegistry.requiresConfirmation("doc_restore_checkpoint")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        checkpoints = mock(DocumentCheckpointService.class);
        orchestrator = build(checkpoints, mock(EditorBridgeService.class));
    }

    private AgentOrchestrator build(DocumentCheckpointService checkpointService, EditorBridgeService bridge) {
        AiContextProperties contextProperties = new AiContextProperties();
        return new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), bridge,
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                checkpointService, new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private static AiMessage call(String name, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("c-" + name).name(name).arguments(args).build()));
    }

    // ------------------------------------------------------------------ #2531 前半：不改文件就不写

    @ParameterizedTest
    @ValueSource(strings = {EP08, "先不要改文件", "不改文档，只列问题。", "先别动合同，等我确认", "请勿修改原文",
            "这次不做任何修改，只给意见", "Review it against the memo. Don't edit the document yet.",
            "Please do not modify the file.", "Don't make any changes for now",
            "不要改合同，只告诉我需要修订的地方", "先不要改文件，看看对方的修订有哪些问题", "先不要修改，列出问题",
            "先别动，看看有什么问题", "这份文件先不要动", "这份文件不需要改动。", "Do not edit; just review",
            "No edits please", "Without editing the document, list the issues",
            // 复审 2 轮：说不改、再问该怎么改——仍是只审不改
            "先不要改文件，列出需要删除的条款", "先不要改文件，告诉我第三条应该改成什么", "合同先不要改，告诉我哪些地方需要调整",
            "先不要改文件，标出风险点在聊天里告诉我", "先不要改，你觉得哪里要加上违约金？",
            "Don't edit the file, tell me what to change", "Don't modify the contract. Which clauses should we delete?"})
    @DisplayName("明确说不改文件的句子：认作只读轮次")
    void explicitNoEditIsRecognised(String message) {
        assertTrue(AgentOrchestrator.forbidsEdits(message), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"不要直接改原文，需要用修订标出来", "不要改原文件，需要另存一份修改版", "不要改合同，把修改建议写成批注",
            "客户说不改合同，帮我写回复", "如果对方不改合同，我们怎么办？", "对方说不改合同，你帮我把第三条改成30天", "把第3条改成30天，其他不要改动正文", "改完后不要改动原件。",
            "帮我改一下合同，不要动正文", "只调整格式，不要改正文", "不要改原文件，另存一份修改后的版本",
            "不要修改协议第3条以外的内容", "把第3条改成五年，不要改其他条款", "不要直接改原文，用修订模式标出来",
            "这里要不要改文件？", "不要改文件名，只改正文里的日期", "Don't change the font, just fix the typo",
            "Do not modify the contract except clause 3", "把期限改成五年", "Don't edit the document without track changes"})
    @DisplayName("限定改动范围、要用修订改、反问——都不是「不改文件」")
    void scopedOrRevisionEditsAreNotNoEdit(String message) {
        assertFalse(AgentOrchestrator.forbidsEdits(message), message);
    }

    @Test
    @DisplayName("说了不改文件：写入工具不下发；模型硬调也不执行，回给它的说明讲清楚原因")
    void noEditTurnOffersAndRunsOnlyReadTools() {
        ScriptModel model = run("conv-ne1", EP08, call(WRITE, "{\"find\":\"三年\",\"replace\":\"五年\"}"),
                AiMessage.from("以上仅为比对，未改动文档。"));
        assertFalse(model.offered.isEmpty());
        for (List<String> round : model.offered) {
            assertFalse(round.contains(WRITE), "写入工具不应下发：" + round);
            assertTrue(round.contains(READ), "只读工具照常下发：" + round);
        }
        verify(toolRegistry, never()).execute(eq(WRITE), any(), any());
        verify(checkpoints, never()).ensureCheckpoint(any(), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().equals(AgentOrchestrator.NO_EDIT_TOOL_REFUSAL)), "拒绝说明交回模型");
    }

    @Test
    @DisplayName("说了不改文件：计划、记忆、新建文件这类不碰既有文件的工具照常可用（复审 1）")
    void noEditTurnKeepsToolsThatDoNotTouchExistingFiles() {
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name(READ).description("read").build(),
                ToolSpecification.builder().name(WRITE).description("write").build(),
                ToolSpecification.builder().name("write_docx").description("new file").build(),
                ToolSpecification.builder().name("todo_write").description("plan").build(),
                ToolSpecification.builder().name("dispatch_subtask").description("sub").build(),
                ToolSpecification.builder().name("ref_edit").description("edit other doc").build()));
        ScriptModel model = run("conv-ne4", "先不要改合同，把意见写成一份备忘录", call("write_docx", "{\"fileName\":\"备忘.docx\"}"),
                AiMessage.from("备忘录已生成。"));
        assertTrue(model.offered.get(0).containsAll(List.of("write_docx", "todo_write")), model.offered.get(0).toString());
        assertFalse(model.offered.get(0).contains("dispatch_subtask"), "子任务不受本轮限制，不给：" + model.offered.get(0));
        assertFalse(model.offered.get(0).contains("ref_edit"), "改另一份打开的文档同样算改文件：" + model.offered.get(0));
        assertFalse(model.offered.get(0).contains(WRITE), model.offered.get(0).toString());
        verify(toolRegistry, times(1)).execute(eq("write_docx"), any(), any());
    }

    @Test
    @DisplayName("XML 兜底路径同口径：说了不改文件，文字调用的写入工具也不执行（复审 6）")
    void noEditTurnBlocksXmlWritesToo() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains(WRITE));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                WRITE, "{\"find\":\"三年\"}", WRITE + "(...)", null)));
        ScriptModel model = run("conv-ne3", EP08, AiMessage.from("<tool_code>" + WRITE + "(find='三年')</tool_code>"),
                AiMessage.from("未改动文档。"));
        verify(toolRegistry, never()).execute(eq(WRITE), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m.toString().contains("The user said not to change the file")),
                "拒绝说明交回模型");
    }

    @Test
    @DisplayName("没说不改文件的普通请求：写入工具照常下发、照常执行（不误伤）")
    void ordinaryEditStillWrites() {
        ScriptModel model = run("conv-ne2", "把第4.1条的三年改成五年", call(WRITE, "{\"find\":\"三年\",\"replace\":\"五年\"}"),
                AiMessage.from("已改为五年。"));
        assertTrue(model.offered.get(0).contains(WRITE), model.offered.get(0).toString());
        verify(toolRegistry, times(1)).execute(eq(WRITE), any(), any());
    }

    @Test
    @DisplayName("说了不改文件、回答里有「已…修改」字样：不催模型「真正执行修改」")
    void noEditTurnIsNotNudgedToEdit() {
        var g = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        g.activeDocKind = "docx";
        g.userMessage = EP08;
        assertFalse(AgentOrchestrator.claimsUnexecutedEdit(g, "要点已经修改为五年，协议仍写三年。"));
    }

    // ------------------------------------------------------------------ #2531 后半：确认后的恢复要有快照可恢复

    @Test
    @DisplayName("回答「恢复文档快照」确认卡：本轮快照不清，按原参数重放恢复")
    void confirmingRestoreKeepsTheCheckpoint() {
        String args = "{\"confirmation\":\"discard_current_turn_changes\",\"reason\":\"用户要求不改\"}";
        run("conv-rs", "把第3条地域补上越南", call("doc_restore_checkpoint", args));
        verify(toolRegistry, never()).execute(eq("doc_restore_checkpoint"), any(), any());
        String card = null;
        for (int i = 0; i < sseEvents.size(); i++) if ("ask_user".equals(sseEvents.get(i))) card = sseData.get(i);
        assertNotNull(card, "恢复要先确认");
        String id = cn.hutool.json.JSONUtil.parseObj(card).getStr("id");
        clearInvocations(checkpoints);

        run("conv-rs", "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- 执行\n</ask_user_answer>",
                AiMessage.from("已恢复。"));
        verify(checkpoints, never()).clearForNewRun(any());
        verify(toolRegistry, times(1)).execute(eq("doc_restore_checkpoint"), eq(args), any());
    }

    @Test
    @DisplayName("真实快照服务：答「执行」后的重放恢复真的找得到本轮快照并写回")
    void confirmedRestoreFindsTheSnapshotWithTheRealService() throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        com.checkba.model.entity.ProjectFile file = new com.checkba.model.entity.ProjectFile();
        file.setId(1L); file.setName("02-技术许可协议（草稿）.docx"); file.setFilePath("projects/1/02.docx");
        when(files.getFile(1L)).thenReturn(file);
        when(files.getFileBytes(1L)).thenReturn("原稿".getBytes());
        com.checkba.storage.StorageServiceFactory factory = mock(com.checkba.storage.StorageServiceFactory.class);
        com.checkba.storage.StorageService storage = mock(com.checkba.storage.StorageService.class);
        when(factory.getStorageService()).thenReturn(storage);
        when(storage.load(anyString())).thenReturn(new org.springframework.core.io.ByteArrayResource("原稿".getBytes()));
        // 编辑器指令按线程上的当前会话寻址（EditorBridgeService 的 ThreadLocal）：没设就回「No active conversation」，
        // 与真机一致（dev-board#2531 真机复测：确认后的重放跑在 runLoop 设会话之前，prepare 阶段就失败）
        ThreadLocal<String> current = new ThreadLocal<>();
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        doAnswer(inv -> { current.set(inv.getArgument(0)); return null; }).when(bridge).setCurrentConversationId(any());
        doAnswer(inv -> { current.remove(); return null; }).when(bridge).clearCurrentConversationId();
        when(bridge.getCurrentConversationId()).thenAnswer(inv -> current.get());
        List<String> addressed = new CopyOnWriteArrayList<>();
        when(bridge.executeEditorCommand(eq("doc_checkpoint_restore"), any())).thenAnswer(inv -> {
            addressed.add(String.valueOf(current.get()));
            return current.get() == null
                    ? "{\"error\": \"No active conversation. Please ensure a document is open.\"}" : "{\"success\":true}";
        });
        var members = mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        DocumentCheckpointService real = new DocumentCheckpointService(files, factory, bridge,
                new com.fasterxml.jackson.databind.ObjectMapper(), members);
        orchestrator = build(real, bridge);
        List<String> results = new CopyOnWriteArrayList<>();
        when(toolRegistry.execute(eq("doc_restore_checkpoint"), any(), any())).thenAnswer(inv -> {
            String out = real.restore("conv-real", 7L);
            results.add(out);
            return new ToolRegistry.ToolResult(out, null, !out.startsWith("Error"));
        });
        String args = "{\"confirmation\":\"discard_current_turn_changes\",\"reason\":\"用户要求不改\"}";
        run("conv-real", "把第3条地域补上越南", call("doc_restore_checkpoint", args));
        real.ensureCheckpoint("conv-real", 1L, 7L); // 本轮第一次修改前建的快照
        String card = null;
        for (int i = 0; i < sseEvents.size(); i++) if ("ask_user".equals(sseEvents.get(i))) card = sseData.get(i);
        String id = cn.hutool.json.JSONUtil.parseObj(card).getStr("id");
        run("conv-real", "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- 执行\n</ask_user_answer>",
                AiMessage.from("已恢复。"));
        assertEquals(1, results.size());
        assertTrue(results.get(0).startsWith("已将《02-技术许可协议（草稿）.docx》恢复"), results.get(0));
        verify(storage).save(eq("projects/1/02.docx"), any());
        assertFalse(real.hasCheckpoint("conv-real"), "恢复成功后清快照，「撤销本次 AI 修改」不会再写回一次");
        assertTrue(!addressed.isEmpty() && addressed.stream().allMatch("conv-real"::equals), "编辑器指令发给本会话：" + addressed);
    }

    @Test
    @DisplayName("答的是别的确认卡（不是恢复快照）：照旧清上一轮快照（复审 5）")
    void otherConfirmationAnswersStillClear() {
        when(toolRegistry.requiresConfirmation("move_to_trash")).thenReturn(true);
        run("conv-rs3", "把草稿删了", call("move_to_trash", "{\"targetsJson\":\"[1]\"}"));
        String card = null;
        for (int i = 0; i < sseEvents.size(); i++) if ("ask_user".equals(sseEvents.get(i))) card = sseData.get(i);
        String id = cn.hutool.json.JSONUtil.parseObj(card).getStr("id");
        clearInvocations(checkpoints);
        run("conv-rs3", "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- 取消\n</ask_user_answer>",
                AiMessage.from("好"));
        verify(checkpoints, times(1)).clearForNewRun("conv-rs3");
    }

    @Test
    @DisplayName("普通新一轮照旧先清上一轮快照")
    void ordinaryRunStillClearsTheCheckpoint() {
        run("conv-rs2", "看一下第3条", AiMessage.from("第3条约定地域为中国大陆。"));
        verify(checkpoints, times(1)).clearForNewRun("conv-rs2");
    }

    // ------------------------------------------------------------------ #2532：别把条款审阅当成「列事项」

    @Test
    @DisplayName("开着文档审阅「…期限和分许可条款，列出…」：不追问事项")
    void reviewMentioningTermsIsNotAListRequest() {
        var g = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        g.activeDocKind = "docx";
        g.userMessage = EP08;
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(g, AgentMode.AGENT));
        var noDoc = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        noDoc.userMessage = EP08;
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(noDoc, AgentMode.AGENT), "逗号隔开的两个分句不连成「期限…列出」");
        var docTerms = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        docTerms.activeDocKind = "docx";
        docTerms.userMessage = "列出合同中的付款期限";
        assertNull(AgentOrchestrator.relistNudgeIfNeeded(docTerms, AgentMode.AGENT), "开着文档时期限指条款");
    }

    @Test
    @DisplayName("真要列事项的仍然催查（开着文档也一样）")
    void realItemListRequestsStillNudge() {
        var g = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        g.activeDocKind = "docx";
        g.userMessage = "这个项目现在有哪些事项？";
        assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(g, AgentMode.AGENT));
        var noDoc = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
        noDoc.userMessage = "期限有哪些";
        assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(noDoc, AgentMode.AGENT));
        for (String msg : List.of("我还有哪些期限要处理", "项目里的任务有哪些")) {
            var withDoc = new AgentOrchestrator.RunGuard("conv-t", "run-t", 0L);
            withDoc.activeDocKind = "docx";
            withDoc.userMessage = msg;
            assertNotNull(AgentOrchestrator.relistNudgeIfNeeded(withDoc, AgentMode.AGENT), "开着文档也照样催查（复审 4）：" + msg);
        }
    }

    // ------------------------------------------------------------------ dev-board#2826：只要求标出问题的合同审查

    /** 问题卡的回答：Question 一行是模型写的，里面的「修改」不算律师要求修改。 */
    private static final String CARD_ANSWER = "<ask_user_answer id=\"ask-1\">\nQuestion: 立场不同，修改建议会不同。代表哪一方？\n"
            + "Selected:\n- 代表甲方（买方）\nOther: 按你的判断直接审，直接在合同里标。\n</ask_user_answer>";

    @ParameterizedTest
    @ValueSource(strings = {"审一下这份合同，把问题标出来。", "审查合同，只加批注，不要改正文", "审一下这份补充协议，把风险标注出来",
            "帮我审合同，把问题标出来，修改建议写在批注", "审一下这份合同，标出需要修改的地方", "审查合同，标出风险，不要做任何修改",
            "帮我审合同，指出问题，不要对正文做任何改动", "审一下这份增资协议，把问题标出来", "审查《股权补偿协议》，标出风险点",
            "审一下 增补协议-改定版.docx，把问题标出来", "审查这份办公用房租赁合同，标出问题", "审查合同，只批注", "我们是买方，审一下这份合同，标出对我方不利的条款",
            "Review this contract and flag the problems.", "Review the contract, comments only, don't change the text",
            "Please review the attached agreement for the buyer and point out all risks. Do not amend.", "Check this lease and mark any issues for us"})
    @DisplayName("只要求标出问题：认得出来，回答问题卡之后仍然算")
    void markOnlyIsRecognised(String message) {
        assertEquals(MarkOnlyRequest.Decision.MARK, MarkOnlyRequest.decide(List.of(message), null), message);
        assertEquals(MarkOnlyRequest.Decision.MARK, MarkOnlyRequest.decide(List.of(message, CARD_ANSWER), null), message);
    }

    /** 任何一处多出来的话都不能当成「只标注」：明白要改的给改，说不清的先问；这些句子大多来自复审时的试验。 */
    @ParameterizedTest
    @ValueSource(strings = {"审一下这份合同", "审查合同，用修订标出来", "审一下这份合同，把问题标出来并直接改掉",
            "把问题标出来，错别字顺手改了", "标出问题，并把甲方名称换成华兴公司", "标出风险，再增加一条管辖条款", "标出问题，违约金降到10%",
            "指出问题，能优化的直接优化", "指出问题后帮我修", "标出问题后修改", "标出问题后直接修正", "把违约金调到5%标出来", "做批注和修订",
            "标出问题，发现不对直接改", "有问题别客气直接改，标出来", "标出问题，不合理的改掉", "标出问题，不需要的条款改一下", "标出问题，别处的错字改过来",
            "标出问题，加条款", "标出问题，划掉第8条", "标出问题，管辖弄成上海", "标出问题，违约金定为5%", "审一下，标出问题，出个修订版",
            "Review this agreement and mark up the changes", "Flag the issues and fix the typos", "Please mark it up for the buyer",
            "Flag the risks and add a governing law clause", "Flag issues and tighten the indemnity", "Fix any issues you flag",
            "Review this contract and mark your changes", "annotate your edits", "resolve every issue you flag", "Flag the issues and draft the clauses",
            "Flag the issues, don't hesitate to change the wording", "Flag problems and strike clause 8",
            "标出问题，这个改成对我方有利的条款", "标出问题，把这个违约金降低一半写进合同", "标出问题，这份帮我重写成有利于我方的合同",
            "标出问题后直接修改股权转让协议.docx", "标出问题，补充合同条款", "标出问题，请补充协议条款", "标出问题，直接补充协议内容", "标出问题 修订股权转让协议.docx", "标出问题，把修改意见直接上正文", "标出问题，把风险都给对方", "标出问题，把甲方标为乙方", "标出问题，修改建议放在正文里",
            "Flag the issues and act on them", "Flag the issues and comment out the clauses"})
    @DisplayName("没有限定方式、或还有任何别的要求：不算只标注")
    void anythingElseIsNotMarkOnly(String message) {
        assertNotEquals(MarkOnlyRequest.Decision.MARK, MarkOnlyRequest.decide(List.of(message), null), message);
    }

    @Test
    @DisplayName("先只要求标注、后来又要求改：从那时起可以改")
    void laterWishToChangeCounts() {
        assertEquals(MarkOnlyRequest.Decision.EDIT, MarkOnlyRequest.decide(List.of("审一下这份合同，把问题标出来", CARD_ANSWER, "第三条改成30天"), null));
    }

    private void contractReviewActive() {
        var skill = new com.checkba.service.ai.skill.SkillDefinition();
        skill.setId("contract-review");
        when(skillRouter.activeSkills(any())).thenReturn(List.of(new SkillRouter.ActiveSkill(skill, "合同审查", SkillRouter.SOURCE_AUTO)));
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(java.util.stream.Stream.of(READ, WRITE, "doc_add_comments", "todo_write")
                .map(n -> ToolSpecification.builder().name(n).description(n).build()).toList());
        when(toolRegistry.changesExistingFiles("doc_add_comments")).thenReturn(true);
    }

    @Test
    @DisplayName("只标注的合同审查：改正文的工具不下发、点名也不执行；批注照写")
    void markOnlyReviewKeepsTheText() {
        contractReviewActive();
        ScriptModel model = run("c-mark", "审一下这份合同，把问题标出来。", call(WRITE, "{}"), call("doc_add_comments", "{}"), AiMessage.from("<final>已标注</final>"));
        assertFalse(model.offered.get(0).contains(WRITE));
        assertTrue(model.offered.get(0).contains("doc_add_comments"));
        assertFalse(model.offered.get(0).contains("todo_write"), "只标注的审查不建任务清单");
        assertTrue(model.lastMessages.toString().contains("按批注修改"), "要告诉律师怎么拿到修改");
        verify(toolRegistry, never()).execute(eq(WRITE), any(), any());
        verify(toolRegistry).execute(eq("doc_add_comments"), any(), any());
    }

    /** 正文五段；每次批注提交依次返回给定回执。 */
    private void secondPassOver(String... receipts) {
        contractReviewActive();
        String body = java.util.stream.IntStream.range(0, 5).mapToObj(i -> "段" + i + "条".repeat(3000)).collect(java.util.stream.Collectors.joining("\\n"));
        when(toolRegistry.execute(eq("doc_get_document_text"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("{\"text\":\"" + body + "\"}", null, true));
        AtomicInteger n = new AtomicInteger();
        when(toolRegistry.execute(eq("doc_add_comments"), any(), any())).thenAnswer(inv ->
                new ToolRegistry.ToolResult(receipts[Math.min(n.getAndIncrement(), receipts.length - 1)], null, true));
    }

    private static final String WRITTEN = "{\"added\":1,\"requested\":1,\"failed\":[]}";
    private static final String NOTHING_NEW = ToolRegistry.ToolResult.UNCHANGED_PREFIX + "清单是空的";

    @Test
    @DisplayName("第二遍：连着几段都没有新问题也走到最后一段，不当成原地打转")
    void emptyPartsAreNotALoop() {
        secondPassOver(WRITTEN, NOTHING_NEW);
        AiMessage empty = call("doc_add_comments", "{\"commentsJson\":\"[]\"}");
        ScriptModel model = run("c-parts", "审一下这份合同，把问题标出来。", call("doc_add_comments", "{}"),
                empty, empty, empty, empty, empty, AiMessage.from("<final>已标注</final>"));
        assertEquals(7, model.calls.get());
        assertTrue(model.lastMessages.toString().contains("5/5"));
        assertTrue(model.lastMessages.toString().contains("第二遍已经过完全文"));
    }

    @Test
    @DisplayName("第二遍：一批中途断了，不说「前面的已经写入」，也不往下翻")
    void brokenBatchDoesNotAdvance() {
        secondPassOver("{\"added\":2,\"requested\":10,\"failed\":[],\"stopped\":\"没有回应\",\"unknown\":3,\"outcomeUnknown\":true,\"notWritten\":\"4-10\"}");
        ScriptModel model = run("c-broken", "审一下这份合同，把问题标出来。", call("doc_add_comments", "{}"), AiMessage.from("<final>已标注</final>"));
        assertFalse(model.lastMessages.toString().contains("第二遍审查"));
    }

    @Test
    @DisplayName("第二遍：清单格式不对、一条都没执行，再错一次也不往下翻")
    void rejectedListDoesNotAdvance() {
        secondPassOver(WRITTEN, "Error: commentsJson 不是合法的 JSON 数组");
        ScriptModel model = run("c-rejected", "审一下这份合同，把问题标出来。", call("doc_add_comments", "{}"),
                call("doc_add_comments", "{\"a\":1}"), call("doc_add_comments", "{\"a\":2}"), AiMessage.from("<final>已标注</final>"));
        assertTrue(model.lastMessages.toString().contains("1/5"));
        assertFalse(model.lastMessages.toString().contains("2/5"));
    }

    @Test
    @DisplayName("第二遍：同一轮里批注之后还调了别的工具，照样给出下一段")
    void otherToolInTheSameRoundKeepsThePass() {
        secondPassOver(WRITTEN);
        AiMessage both = AiMessage.from(List.of(
                ToolExecutionRequest.builder().id("1").name("doc_add_comments").arguments("{}").build(),
                ToolExecutionRequest.builder().id("2").name(READ).arguments("{}").build()));
        ScriptModel model = run("c-both", "审一下这份合同，把问题标出来。", both, AiMessage.from("<final>已标注</final>"));
        assertTrue(model.lastMessages.toString().contains("1/5"));
    }

    @Test
    @DisplayName("第二遍：写完批注又打开了别的文件，不拿那份文件接着翻")
    void openingAnotherFileAfterTheBatchHoldsThePass() {
        secondPassOver(WRITTEN);
        AiMessage both = AiMessage.from(List.of(
                ToolExecutionRequest.builder().id("1").name("doc_add_comments").arguments("{}").build(),
                ToolExecutionRequest.builder().id("2").name("doc_open_file").arguments("{\"fileId\":\"12\"}").build()));
        ScriptModel model = run("c-other", "审一下这份合同，把问题标出来。", both, AiMessage.from("<final>已标注</final>"));
        assertFalse(model.lastMessages.toString().contains("第二遍审查"));
        verify(toolRegistry, never()).execute(eq("doc_get_document_text"), any(), any());
    }

    private static AiMessage read() {
        return call("doc_get_document_text", "{}");
    }

    private static AiMessage batch(String... comments) {
        String items = java.util.Arrays.stream(comments).map(c -> "{\\\"anchorText\\\":\\\"原" + c + "\\\",\\\"comment\\\":\\\"" + c + "\\\"}")
                .collect(java.util.stream.Collectors.joining(","));
        return call("doc_add_comments", "{\"commentsJson\":\"[" + items + "]\"}");
    }

    /** 核对那几次调用的回答；null = 调不通。返回核对收到的提示词（核算数字的那次不算在内）。 */
    private static final String FIRST_CHECK = "[{\"n\":1,\"holds\":\"false\",\"level\":2},{\"n\":2,\"holds\":\"true\",\"level\":1},"
            + "{\"n\":3,\"holds\":\"part\",\"level\":2,\"do\":\"fix\",\"comment\":\"丙改\"}]";

    private List<String> checkAnswers(String answer) {
        return checkAnswers("{}", answer);
    }

    private List<String> checkAnswers(String figures, String answer) {
        return checkAnswers(figures, answer, answer);
    }

    /** second：要删的几条再问一次时的回答。 */
    private List<String> checkAnswers(String figures, String first, String second) {
        when(chatModelFactory.nativeToolProtocol(any())).thenReturn(true);
        List<String> prompts = new CopyOnWriteArrayList<>();
        var checker = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        when(checker.generate(any(ChatMessage.class))).thenAnswer(inv -> {
            String prompt = ((UserMessage) inv.getArgument(0)).singleText();
            if (prompt.contains("你只负责从上面的合同里把数字")) return dev.langchain4j.model.output.Response.from(AiMessage.from(figures));
            prompts.add(prompt);
            String answer = prompts.size() == 1 ? first : second;
            if (answer == null) throw new IllegalStateException("timeout");
            return dev.langchain4j.model.output.Response.from(AiMessage.from(answer));
        });
        when(chatModelFactory.getChatModel(eq(MODEL), any(java.time.Duration.class), any())).thenReturn(checker);
        return prompts;
    }

    /** 收尾读回时文档里有的批注。 */
    private void inDocument(String... comments) {
        String listed = java.util.Arrays.stream(comments).map(c -> "{\"content\":\"" + c + "\"}").collect(java.util.stream.Collectors.joining(","));
        when(toolRegistry.execute(eq("doc_get_comments"), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\"comments\":[" + listed + "]}", null, true));
    }

    /** 律师在对话里看到的话（工具过程卡不算）。 */
    private String said() {
        return java.util.stream.IntStream.range(0, sseData.size()).filter(i -> "text_delta".equals(sseEvents.get(i))).mapToObj(sseData::get)
                .filter(d -> !d.contains("<process name=") && !d.contains("<tool_output"))
                .collect(java.util.stream.Collectors.joining());
    }

    private List<String> written() {
        var args = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(toolRegistry, org.mockito.Mockito.atLeast(0)).execute(eq("doc_add_comments"), args.capture(), any());
        return args.getAllValues();
    }

    private static final AiMessage EMPTY = call("doc_add_comments", "{\"commentsJson\":\"[]\"}");
    private static final AiMessage CLAIMS_ALL = AiMessage.from("<final>写了甲、乙、丙三条批注</final>");

    @Test
    @DisplayName("只标注的审查：全文看完、整张清单核对过，才一次写入；收尾只说文档里真有的，删掉的不提")
    void commentsAreHeldCheckedAndWrittenOnce() {
        secondPassOver(WRITTEN);
        inDocument("甲", "丙改");
        List<String> prompts = checkAnswers("{}", FIRST_CHECK, "[{\"n\":1,\"holds\":\"true\",\"level\":1}]");
        ScriptModel model = run("c-held", "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, batch("丙"), EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertEquals(2, prompts.size());
        assertTrue(prompts.get(0).contains("段4") && prompts.get(0).contains("3. 挂在：原丙"), "核对要拿到全文和整张清单");
        assertTrue(prompts.get(1).contains("段4") && prompts.get(1).contains("1. 挂在：原乙") && !prompts.get(1).contains("原甲"), "要删的单独再问一次");
        assertEquals(1, written().size());
        assertTrue(written().get(0).contains("甲") && written().get(0).contains("丙改") && !written().get(0).contains("乙"), written().get(0));
        assertEquals(7, model.calls.get(), "收尾由程序写，不再多跑一轮");
        assertTrue(said().contains("写了 2 条批注，正文没有改动") && said().contains("丙改"), said());
        assertFalse(said().contains("乙"), said());
        assertTrue(sseEvents.contains("bubble_end"));
    }

    @Test
    @DisplayName("要删的再问一次：没答成、改口了，都照写")
    void removalNeedsASecondOpinion() {
        for (String second : new String[]{null, "[{\"n\":1,\"holds\":\"part\",\"level\":2}]"}) {
            org.mockito.Mockito.clearInvocations(toolRegistry);
            secondPassOver(WRITTEN);
            checkAnswers("{}", FIRST_CHECK, second);
            run("c-second" + second, "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, batch("丙"), EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
            assertTrue(written().get(0).contains("乙"), written().get(0));
        }
    }

    @Test
    @DisplayName("回执说写了、文档里却读不到：收尾说没能确认，不算在写了的条数里")
    void closingFollowsTheDocumentNotTheReceipt() {
        secondPassOver(WRITTEN);
        inDocument("甲");
        checkAnswers(null);
        run("c-readback", "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertTrue(said().contains("写了 1 条批注") && said().contains("没能确认下面的批注写进了文档"), said());
        assertTrue(said().indexOf("乙") > said().indexOf("没能确认"), said());
    }

    @Test
    @DisplayName("模型边写边说的话不放出去：那是照它的印象说的；提问照样给律师看")
    void nothingIsClaimedBeforeTheCheck() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        AiMessage talks = AiMessage.from("我已经写了二十条批注。", batch("甲").toolExecutionRequests());
        run("c-talk", "审一下这份合同，把问题标出来。", read(), talks, EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertFalse(said().contains("二十条"), said());
        run("c-ask", "审一下这份合同，把问题标出来。", AiMessage.from("请问我方代表哪一方？"));
        assertTrue(said().contains("请问我方代表哪一方"), said());
    }

    @Test
    @DisplayName("律师还要求了别的：批注的情况由系统说，模型只补答另一件事")
    void otherRequestsAreStillAnswered() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        ScriptModel model = run("c-more", "审一下这份合同，把问题标出来。另外告诉我争议去哪个法院。", read(), batch("甲"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY,
                AiMessage.from("<final>争议由上海的法院管辖。</final>"));
        assertEquals(8, model.calls.get());
        assertTrue(model.lastMessages.toString().contains("批注已经写进文档"));
        assertTrue(said().contains("写了 1 条批注") && said().contains("争议由上海的法院管辖"), said());
        assertEquals(said().indexOf("</final>"), said().lastIndexOf("</final>"), said());
    }

    @Test
    @DisplayName("程序算出来对不上的数：看最后一段时告诉模型")
    void figuresReachTheReview() {
        secondPassOver(WRITTEN);
        String body = java.util.stream.IntStream.range(0, 5).mapToObj(i -> "段" + i + " 1,200,000元 300,000元 合计1,700,000元" + "条".repeat(3000)).collect(java.util.stream.Collectors.joining("\\n"));
        when(toolRegistry.execute(eq("doc_get_document_text"), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\"text\":\"" + body + "\"}", null, true));
        checkAnswers("{\"totals\":[{\"at\":\"附件一\",\"what\":\"价款\",\"items\":[\"1,200,000\",\"300,000\"],\"total\":\"1,700,000\"}]}", null);
        ScriptModel model = run("c-figures", "审一下这份合同，把问题标出来。", read(), batch("甲"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertTrue(model.lastMessages.toString().contains("相差 200,000.00"));
    }

    @Test
    @DisplayName("回答提问之后没重读正文就交批注：不收，让它先读；读过再交照收")
    void commentsWithoutReadingAreNotAccepted() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        ScriptModel model = run("c-unread", "审一下这份合同，把问题标出来。", batch("编"), read(), batch("甲"), CLAIMS_ALL);
        assertTrue(model.lastMessages.toString().contains(AgentOrchestrator.UNREAD_LIST_REFUSAL));
        assertEquals(1, written().size());
        assertTrue(written().get(0).contains("甲") && !written().get(0).contains("编"), written().get(0));
    }

    @Test
    @DisplayName("核对没有成功：原清单照写，一条不少")
    void failedCheckKeepsEveryComment() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        run("c-nocheck", "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertEquals(1, written().size());
        assertTrue(written().get(0).contains("甲") && written().get(0).contains("乙"));
        assertTrue(said().contains("写了 2 条批注"), said());
    }

    @Test
    @DisplayName("模型没看完就收尾：收着的批注照样核对、写入，收尾仍由程序写")
    void heldCommentsSurviveAnEarlyEnd() {
        secondPassOver(WRITTEN);
        List<String> prompts = checkAnswers("[{\"n\":1,\"level\":2,\"holds\":\"false\"}]");
        run("c-early", "审一下这份合同，把问题标出来。", read(), batch("甲"), CLAIMS_ALL);
        assertEquals(1, prompts.size());
        assertEquals(1, written().size());
        assertTrue(said().contains("写了 1 条批注") && !said().contains("三条批注"), said());
    }

    @Test
    @DisplayName("某一段的结果没用工具交、写成了文字：[] 当没有新问题，写出来的清单照收，全文照样看完再写")
    void resultsTypedAsTextDoNotEndTheReview() {
        secondPassOver(WRITTEN);
        inDocument("甲", "乙", "丙");
        checkAnswers(null);
        AiMessage none = AiMessage.from("[]"), typed = AiMessage.from("```json\n[{\"anchorText\":\"原乙\",\"comment\":\"乙\"}]\n```");
        ScriptModel model = run("c-astext", "审一下这份合同，把问题标出来。", read(), batch("甲"), none, typed, none, none, batch("丙"));
        assertEquals(7, model.calls.get());
        assertTrue(model.lastMessages.toString().contains("5/5"));
        assertEquals(1, written().size());
        assertTrue(written().get(0).contains("甲") && written().get(0).contains("乙") && written().get(0).contains("丙"), written().get(0));
        assertTrue(said().contains("写了 3 条批注") && !said().contains("anchorText") && !said().contains("[]"), said());
    }

    @Test
    @DisplayName("最后一段的结果写成了文字：一样收下、核对、写入、收尾")
    void lastResultTypedAsText() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        AiMessage none = AiMessage.from("<final>[]</final>");
        ScriptModel model = run("c-lasttext", "审一下这份合同，把问题标出来。", read(), batch("甲"), none, none, none, none,
                AiMessage.from("[{\"anchorText\":\"原乙\",\"comment\":\"乙\"}]"));
        assertEquals(7, model.calls.get());
        assertEquals(1, written().size());
        assertTrue(written().get(0).contains("乙"), written().get(0));
    }

    @Test
    @DisplayName("换文件之前先把收着的写进原来那份")
    void heldCommentsAreWrittenBeforeAnotherFileOpens() {
        secondPassOver(WRITTEN);
        checkAnswers(null);
        run("c-switch", "审一下这份合同，把问题标出来。", read(), batch("甲"), call("doc_open_file", "{\"fileId\":\"12\"}"), CLAIMS_ALL);
        var order = org.mockito.Mockito.inOrder(toolRegistry);
        order.verify(toolRegistry).execute(eq("doc_add_comments"), any(), any());
        order.verify(toolRegistry).execute(eq("doc_open_file"), any(), any());
    }

    @Test
    @DisplayName("最后一次写入有没写成的：把整条交回去；补发成功的算写了，不再列为没写成")
    void failedItemsComeBackWhole() {
        secondPassOver("{\"added\":1,\"requested\":2,\"failed\":[{\"index\":2,\"anchorText\":\"原乙\",\"error\":\"没有找到\"}]}", WRITTEN);
        checkAnswers(null);
        ScriptModel model = run("c-resend", "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, batch("乙"), CLAIMS_ALL);
        assertTrue(model.lastMessages.toString().contains("\"resend\":[{\"anchorText\":\"原乙\",\"comment\":\"乙\"}]"), model.lastMessages.toString());
        assertEquals(2, written().size(), "补发的直接写");
        assertTrue(said().contains("写了 2 条批注") && !said().contains("没能写进文档"), said());
    }

    @Test
    @DisplayName("一直没写成的：收尾说清楚哪条没有写进文档")
    void whatCouldNotBeWrittenIsSaid() {
        secondPassOver("{\"added\":1,\"requested\":2,\"failed\":[{\"index\":2,\"anchorText\":\"原乙\",\"error\":\"没有找到\"}]}");
        checkAnswers(null);
        run("c-missing", "审一下这份合同，把问题标出来。", read(), batch("甲", "乙"), EMPTY, EMPTY, EMPTY, EMPTY, EMPTY, CLAIMS_ALL);
        assertTrue(said().contains("写了 1 条批注") && said().indexOf("乙") > said().indexOf("下面 1 条没能写进文档"), said());
    }

    @Test
    @DisplayName("没说只标注还是要改：改正文的工具不给，提醒 AI 先问一句")
    void unclearReviewAsksFirst() {
        contractReviewActive();
        ScriptModel model = run("c-open", "审一下这份合同", call(WRITE, "{}"), AiMessage.from("<final>完成</final>"));
        assertFalse(model.offered.get(0).contains(WRITE));
        assertTrue(model.lastMessages.toString().contains(AgentOrchestrator.UNCLEAR_NOTE_ZH));
        verify(toolRegistry, never()).execute(eq(WRITE), any(), any());
    }

    @Test
    @DisplayName("明白要求修改的合同审查：照旧可以修订；问题卡里点了直接修订的也是")
    void askedForChangesMayRevise() {
        contractReviewActive();
        ScriptModel model = run("c-edit", "审一下这份合同，有问题的地方直接改", call(WRITE, "{}"), AiMessage.from("<final>已修订</final>"));
        assertTrue(model.offered.get(0).contains(WRITE));
        assertTrue(model.offered.get(0).contains("todo_write"));
        assertFalse(model.lastMessages.toString().contains(AgentOrchestrator.UNCLEAR_NOTE_ZH));
        verify(toolRegistry).execute(eq(WRITE), any(), any());
        ScriptModel card = run("c-card", CARD_ANSWER.replaceAll("(?s)Selected:.*", "Selected:\n- 甲方（买方）·直接修订\n</ask_user_answer>"), AiMessage.from("<final>完成</final>"));
        assertTrue(card.offered.get(0).contains(WRITE));
    }

    @Test
    @DisplayName("只标注的合同审查：不派子任务（子任务的工具不受本轮限制）")
    void markOnlyReviewSendsNoSubtask() {
        contractReviewActive();
        run("c-sub", "审一下这份合同，把问题标出来。", call("dispatch_subtask", "{}"), AiMessage.from("<final>已标注</final>"));
        verify(toolRegistry, never()).execute(eq("dispatch_subtask"), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"买方", "代表甲方", "甲", "上海那家", "恒嘉供应链管理有限公司", "我们是买方，重点看风险", "买方，不要改正文", "中立", "都行",
            "The buyer", "party A, thanks", "We represent the landlord."})
    @DisplayName("直接打字回答「代表哪一方」：原来的只标注仍然算数")
    void typedReplyKeepsMarkOnly(String reply) {
        assertEquals(MarkOnlyRequest.Decision.MARK, MarkOnlyRequest.decide(List.of("审一下这份合同，把问题标出来。", reply), reply), reply);
    }

    @ParameterizedTest
    @ValueSource(strings = {"买方，有问题的直接改", "买方，违约金统一到万分之五", "甲方名称换成华兴公司", "按你的建议处理", "甲方，违约金定为5%", "把管辖弄成上海",
            "划掉第8条", "把第3条的地域写上越南", "都行，出个修订版", "按你说的改", "Buyer. Please fix the typos too", "The buyer, and update clause 5",
            "Buyer, and set the term to five years", "Buyer. Make the cap 10%", "strike clause 8", "reduce the penalty to 5%", "直接改合同.docx", "帮我修订偏向我们这边", "责任全推给对方公司", "直接redline给我们公司", "乙方应为华兴公司", "更正为华兴有限公司",
            "变更为华兴有限公司", "乙方更名华兴有限公司", "补上担保人华兴有限公司", "风险转移至华兴有限公司", "重拟一版保护华兴有限公司", "起草一版有利于华兴有限公司",
            "丙方也列上华兴有限公司", "放宽期限支持华兴那家", "管辖挪到华兴那家", "乙方名称少了有限两字应是华兴有限公司", "Now translate it into English"})
    @DisplayName("回答里还有别的要求：照做")
    void typedReplyWithAnythingElseLiftsIt(String reply) {
        assertNotEquals(MarkOnlyRequest.Decision.MARK, MarkOnlyRequest.decide(List.of("审一下这份合同，把问题标出来。", reply), reply), reply);
    }

    /** 上一轮停在「代表哪一方」上，这一轮直接打字；技能不会因为这句话重新生效。 */
    private ScriptModel typedAnswer(String conversationId, String reply, List<String> askedInstructions) {
        contractReviewActive();
        when(skillRouter.activeSkills(any())).thenReturn(List.of());
        AgentInboxService inbox = mock(AgentInboxService.class);
        when(inbox.openQuestion(eq(conversationId), eq(1L), eq(7L), any())).thenReturn(
                new AgentInboxService.Clarification(askedInstructions, List.of("contract-review"), null, null));
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "inboxService", inbox);
        return run(conversationId, reply, call(WRITE, "{}"), AiMessage.from("<final>完成</final>"));
    }

    @Test
    @DisplayName("没点问题卡、直接打「买方」：改正文的工具仍不下发、不执行")
    void typedAnswerKeepsTheText() {
        ScriptModel model = typedAnswer("c-typed", "买方", List.of("审一下这份合同，把问题标出来。"));
        assertFalse(model.offered.get(0).contains(WRITE));
        verify(toolRegistry, never()).execute(eq(WRITE), any(), any());
    }

    @Test
    @DisplayName("打字回答里要求改、或原来就要求改：照改")
    void typedAnswerMayAskForChanges() {
        assertTrue(typedAnswer("c-typed-2", "买方，有问题的直接改", List.of("审一下这份合同，把问题标出来。")).offered.get(0).contains(WRITE));
        assertTrue(typedAnswer("c-typed-3", "买方", List.of("审一下这份合同，有问题就修订")).offered.get(0).contains(WRITE));
        verify(toolRegistry, times(2)).execute(eq(WRITE), any(), any());
    }
}
