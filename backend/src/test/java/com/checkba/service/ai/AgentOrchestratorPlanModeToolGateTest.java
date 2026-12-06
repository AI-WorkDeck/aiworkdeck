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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PLAN 模式（「计划并确认」）在用户批准前不得改动任何东西（dev-board#1978）：写入类工具不下发，
 * 模型照样调（原生或 XML 文本）也在分发前拒绝；只读工具照常可用；AGENT 模式不受影响。
 */
class AgentOrchestratorPlanModeToolGateTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String WRITE_ARGS = "{\"fileId\":\"23\",\"range\":\"D9\",\"values\":\"=SUM(D7:D8)\"}";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ToolRegistry toolRegistry;
    private XmlToolCallParser parser;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;

    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        final List<List<ChatMessage>> seenMessages = new CopyOnWriteArrayList<>();
        final List<List<String>> seenTools = new CopyOnWriteArrayList<>();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            generate(messages, List.of(), handler);
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            seenMessages.add(new ArrayList<>(messages));
            seenTools.add(tools.stream().map(ToolSpecification::name).toList());
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }
    }

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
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

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("在 D9 写公式"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(spec("read_file"), spec("sheet_write_range")));
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.isReadOnlyTool("read_file")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, String mode, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("在 D9 写公式 =SUM(D7:D8)");
        request.setModel(MODEL);
        request.setMode(mode);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private static AiMessage nativeCall(String name, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("t1").name(name).arguments(args).build()));
    }

    private static String toolResultText(ScriptModel model) {
        for (List<ChatMessage> round : model.seenMessages) {
            for (ChatMessage m : round) {
                if (m instanceof ToolExecutionResultMessage r) return r.text();
                if (m instanceof UserMessage u && u.singleText().contains("PLAN mode")) return u.singleText();
            }
        }
        return "";
    }

    @Test
    @DisplayName("PLAN：只下发只读工具，写入工具不在本轮工具表里")
    void planModeOffersOnlyReadOnlyTools() {
        ScriptModel model = run("conv-p0", "PLAN", AiMessage.from("<final>计划如下</final>"));
        assertEquals(List.of("read_file"), model.seenTools.get(0));
    }

    @Test
    @DisplayName("PLAN 原生路径：模型照调写入工具也不执行，模型收到拒绝说明")
    void planModeRefusesNativeWriteCall() {
        ScriptModel model = run("conv-p1", "PLAN", nativeCall("sheet_write_range", WRITE_ARGS),
                AiMessage.from("<final>好的，先出计划</final>"));
        verify(toolRegistry, never()).execute(eq("sheet_write_range"), any(), any());
        assertTrue(toolResultText(model).contains("PLAN mode permits only read-only tools"), toolResultText(model));
    }

    @Test
    @DisplayName("PLAN XML 兜底路径同口径：文本里的写入调用不执行")
    void planModeRefusesXmlWriteCall() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("sheet_write_range"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "sheet_write_range", WRITE_ARGS, "sheet_write_range(...)", null)));
        run("conv-p2", "PLAN",
                AiMessage.from("<process><tool_code>sheet_write_range(fileId='23')</tool_code></process>"),
                AiMessage.from("<final>好的</final>"));
        verify(toolRegistry, never()).execute(eq("sheet_write_range"), any(), any());
    }

    @Test
    @DisplayName("PLAN 只读工具照常执行（规划需要读文件）")
    void planModeStillRunsReadOnlyTools() {
        run("conv-p3", "PLAN", nativeCall("read_file", "{\"fileId\":\"23\"}"), AiMessage.from("<final>读完了</final>"));
        verify(toolRegistry, times(1)).execute(eq("read_file"), any(), any());
    }

    @Test
    @DisplayName("AGENT 模式不受影响：写入工具照常下发并执行")
    void agentModeUnaffected() {
        ScriptModel model = run("conv-a1", "AGENT", nativeCall("sheet_write_range", WRITE_ARGS),
                AiMessage.from("<final>已写入</final>"));
        assertTrue(model.seenTools.get(0).contains("sheet_write_range"), model.seenTools.get(0).toString());
        verify(toolRegistry, times(1)).execute(eq("sheet_write_range"), any(), any());
    }
}
