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
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("u"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name(READ).description("read").build(),
                ToolSpecification.builder().name(WRITE).description("write").build()));
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.isReadOnlyTool(READ)).thenReturn(true);
        when(toolRegistry.hasTool(anyString())).thenReturn(true);
        when(toolRegistry.requiresConfirmation("doc_restore_checkpoint")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiContextProperties contextProperties = new AiContextProperties();
        checkpoints = mock(DocumentCheckpointService.class);
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                checkpoints, new AgentRunStateService(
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
            "Please do not modify the file.", "Don't make any changes for now"})
    @DisplayName("明确说不改文件的句子：认作只读轮次")
    void explicitNoEditIsRecognised(String message) {
        assertTrue(AgentOrchestrator.forbidsEdits(message), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"不要修改协议第3条以外的内容", "把第3条改成五年，不要改其他条款", "不要直接改原文，用修订模式标出来",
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
        verify(checkpoints, never()).ensureCheckpoint(any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().equals(AgentOrchestrator.NO_EDIT_TOOL_REFUSAL)), "拒绝说明交回模型");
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
    }
}
