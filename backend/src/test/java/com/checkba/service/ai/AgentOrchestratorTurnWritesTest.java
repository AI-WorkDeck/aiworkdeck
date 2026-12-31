// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.ai.tools.ToolMeta;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户中途关掉或切走文件，后面的步骤都没执行时，回执里要由程序列明真正写进去的是哪几处。
 * 真模型实测：4 处只写进第 1 处，模型读不到文件就直接收尾，把第 2 处也说成「已改」。
 */
class AgentOrchestratorTurnWritesTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ProjectAiMessageService messageService;
    private ToolRegistry toolRegistry;
    private TodoListService todoListService;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;

    /** 按脚本逐轮吐内容的模型，同时留下最后一轮收到的完整消息栈 */
    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        volatile List<ChatMessage> lastMessages = List.of();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            lastMessages = new ArrayList<>(messages);
            int idx = calls.getAndIncrement();
            AiMessage msg = script.get(Math.min(idx, script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) {
                handler.onNext(msg.text());
            }
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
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
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("读一下这份合同"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        todoListService = mock(TodoListService.class);
        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), todoListService,
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("读一下这份合同");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    @ToolMeta(displayName = "查找替换", category = "document", fileEffect = "MODIFIED")
    public void fakeEdit() {
    }

    @ToolMeta(displayName = "查找", category = "document")
    public void fakeRead() {
    }

    private ToolRegistry.ToolResult result(String tool, String method, String output) throws Exception {
        java.lang.reflect.Method m = getClass().getDeclaredMethod(method);
        return new ToolRegistry.ToolResult(output, new ToolRegistry.RegisteredTool(this, m,
                ToolSpecification.builder().name(tool).build(), m.getAnnotation(ToolMeta.class), false), true);
    }

    private static AiMessage call(String id, String tool, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(id).name(tool).arguments(args).build()));
    }

    private static AiMessage replace(int n) {
        return call("w" + n, "doc_find_replace",
                "{\"findText\":\"第" + n + "处原文\",\"replaceText\":\"第" + n + "处新文\"}");
    }

    private static final AiMessage READ = call("r1", "doc_find_text", "{\"text\":\"第2处原文\"}");
    private static final AiMessage CLAIMS_TWO = AiMessage.from("<final>第1处、第2处已改。</final>");

    /** 模型最后一次请求里，某一步的回执。 */
    private static String receipt(ScriptModel model, String id) {
        return model.lastMessages.stream().filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).filter(m -> id.equals(m.id()))
                .findFirst().orElseThrow().text();
    }

    private static final String WRITTEN = "{\"success\":true,\"replaced\":1}";

    @Test
    @DisplayName("4 处写进 1 处后关掉文件：没执行的那步（读取也算）回执里只列第 1 处")
    void receiptListsWhatWasReallyWritten() throws Exception {
        String notExecuted = EditorBridgeService.notExecutedResultJson();
        when(toolRegistry.execute(any(), any(), any())).thenReturn(
                result("doc_find_replace", "fakeEdit", WRITTEN),
                result("doc_find_text", "fakeRead", notExecuted),
                result("doc_find_replace", "fakeEdit", notExecuted));

        ScriptModel model = run("conv-closed", replace(1), READ, replace(3), CLAIMS_TWO);

        assertEquals(WRITTEN, receipt(model, "w1"), "写成功的回执原样给");
        for (String id : List.of("r1", "w3")) {
            String text = receipt(model, id);
            assertTrue(text.startsWith(notExecuted), text);
            assertTrue(text.contains("只有 1 处") && text.contains("第1处原文") && text.contains("其余修改都没有写入"), text);
            assertFalse(text.contains("第2处原文") || text.contains("第3处原文"), text);
        }
    }

    @Test
    @DisplayName("一处都没写进：替换 0 处、只列出不改的都不算写进")
    void nothingWrittenIsSaidSo() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(
                result("doc_find_replace", "fakeEdit", "{\"success\":true,\"replaced\":0}"),
                result("doc_revisions", "fakeEdit", "{\"success\":true,\"items\":[]}"),
                result("doc_find_text", "fakeRead", EditorBridgeService.notExecutedResultJson()));

        ScriptModel model = run("conv-none", replace(1), call("l1", "doc_revisions", "{\"action\":\"list\"}"),
                READ, CLAIMS_TWO);

        assertTrue(receipt(model, "r1").contains("还没有任何修改写进文件"), receipt(model, "r1"));
    }

    @Test
    @DisplayName("替换多处按处数算；普通报错不附清单")
    void countsReplacementsAndLeavesOrdinaryErrorsAlone() throws Exception {
        String notFound = "{\"error\":\"没有找到这段文字\"}";
        when(toolRegistry.execute(any(), any(), any())).thenReturn(
                result("doc_find_replace", "fakeEdit", "{\"success\":true,\"replaced\":3}"),
                result("doc_find_replace", "fakeEdit", notFound),
                result("doc_find_text", "fakeRead", EditorBridgeService.notExecutedResultJson()));

        ScriptModel model = run("conv-many", replace(1), replace(2), READ, CLAIMS_TWO);

        assertFalse(receipt(model, "w2").contains("按程序记录"), receipt(model, "w2"));
        assertTrue(receipt(model, "r1").contains("只有 3 处"), receipt(model, "r1"));
        assertTrue(receipt(model, "r1").contains("第1处原文」 ×3"), receipt(model, "r1"));
    }

    @Test
    @DisplayName("文本文件替换多处按处数算；命名区域没写操作就是列出，不算写进")
    void countsTextFilesAndIgnoresNamedRangeListing() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(
                result("text_find_replace", "fakeEdit", "已在 备注.md 中替换 3 处（命中 3 处）。改动已进入版本记录。"),
                result("sheet_define_name", "fakeEdit", "{\"success\":true,\"names\":[]}"),
                result("sheet_define_name", "fakeEdit", "{\"success\":true,\"names\":[]}"),
                result("doc_find_text", "fakeRead", EditorBridgeService.notExecutedResultJson()));

        ScriptModel model = run("conv-text", call("t1", "text_find_replace", "{\"fileId\":9,\"find\":\"旧\"}"),
                call("n1", "sheet_define_name", "{\"name\":\"\"}"), call("n2", "sheet_define_name", "{\"op\":\" \"}"),
                READ, CLAIMS_TWO);

        assertTrue(receipt(model, "r1").contains("只有 3 处"), receipt(model, "r1"));
        assertTrue(receipt(model, "r1").contains("「旧」 ×3"), receipt(model, "r1"));
    }

    @Test
    @DisplayName("清单只给模型：界面上那一步和落库的过程里是工具原文")
    void listStaysOutOfTheProcessCard() throws Exception {
        String notExecuted = EditorBridgeService.notExecutedResultJson();
        when(toolRegistry.execute(any(), any(), any())).thenReturn(
                result("doc_find_replace", "fakeEdit", WRITTEN), result("doc_find_text", "fakeRead", notExecuted));

        ScriptModel model = run("conv-card", replace(1), READ, CLAIMS_TWO);

        assertTrue(receipt(model, "r1").contains("System Note"), receipt(model, "r1"));
        String shown = String.join("\n", sseData);
        assertTrue(shown.contains("EDITOR_NOT_EXECUTED"), shown);
        assertFalse(shown.contains("System Note"), shown);
        String saved = org.mockito.Mockito.mockingDetails(messageService).getInvocations().stream()
                .filter(call -> "upsertAssistantMessage".equals(call.getMethod().getName()))
                .map(call -> java.util.Arrays.toString(call.getArguments())).collect(java.util.stream.Collectors.joining());
        assertTrue(saved.contains("EDITOR_NOT_EXECUTED"), saved);
        assertFalse(saved.contains("System Note"), saved);
    }
}
