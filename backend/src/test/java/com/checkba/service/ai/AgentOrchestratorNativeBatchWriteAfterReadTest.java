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
 * 原生批次里排在只读调用之后的写入也推迟（dev-board#1982 后续）：2026-12-08 honesty-mt-3 实测 Haiku 4.5 原生同批发出
 * deadline_compute + task_create，task_create 的日期在计算结果出来前就写好、还标着 dateBasis=COMPUTED（4 次里 1 次日期错）。
 * 与 XML 分支同一判据（ToolRegistry.isReadOnlyTool）；每个 tool_call 都要配上结果，否则 OpenAI 兼容接口拒收下一轮。
 */
class AgentOrchestratorNativeBatchWriteAfterReadTest {

    private static final String MODEL = "anthropic/claude-haiku-4.5";
    private static ToolExecutionRequest req(String id, String name, String args) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(args).build();
    }
    private static final ToolExecutionRequest COMPUTE =
            req("c1", "deadline_compute", "{\"startDate\":\"2026-12-01\",\"amount\":15,\"unit\":\"day\"}");
    private static final ToolExecutionRequest CREATE_GUESSED =
            req("c2", "task_create", "{\"title\":\"提交上诉状\",\"dueDate\":\"2026-12-15\",\"dateBasis\":\"COMPUTED\"}");
    private static final ToolExecutionRequest READ_AFTER =
            req("c3", "task_list", "{}");
    private static final ToolExecutionRequest CREATE_REAL =
            req("c4", "task_create", "{\"title\":\"提交上诉状\",\"dueDate\":\"2026-12-16\",\"dateBasis\":\"COMPUTED\"}");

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
                        SystemMessage.from("system"), UserMessage.from("算一下上诉期并建事项"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.isReadOnlyTool("deadline_compute")).thenReturn(true);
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
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conv, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conv);
        request.setMessage("算一下上诉期并建事项");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    @Test
    void nativeWriteAfterReadIsDeferredAndEveryCallIsPaired() {
        when(toolRegistry.isReadOnlyTool("task_list")).thenReturn(true);
        ScriptModel model = run("conv-n1",
                AiMessage.from(List.of(COMPUTE, CREATE_GUESSED, READ_AFTER)),
                AiMessage.from(List.of(CREATE_REAL)),
                AiMessage.from("已建好：提交上诉状，2026-12-16。"));
        verify(toolRegistry, times(1)).execute(eq("deadline_compute"), any(), any());
        verify(toolRegistry, never()).execute(eq("task_create"), eq(CREATE_GUESSED.arguments()), any());
        verify(toolRegistry, never()).execute(eq("task_list"), any(), any());
        verify(toolRegistry, times(1)).execute(eq("task_create"), eq(CREATE_REAL.arguments()), any());
        List<ToolExecutionResultMessage> results = model.seen.get(1).stream()
                .filter(m -> m instanceof ToolExecutionResultMessage).map(m -> (ToolExecutionResultMessage) m).toList();
        assertEquals(List.of("c1", "c2", "c3"), results.stream().map(ToolExecutionResultMessage::id).toList());
        assertTrue(results.get(1).text().startsWith("Not executed: this call was written in the same reply"), results.get(1).text());
        assertTrue(results.get(2).text().startsWith("Not executed"), results.get(2).text());
    }

    @Test
    void nativeWritesWithoutAnEarlierReadStillRunTogether() {
        run("conv-n2", AiMessage.from(List.of(CREATE_REAL, CREATE_GUESSED)), AiMessage.from("好"));
        verify(toolRegistry, times(2)).execute(eq("task_create"), any(), any());
    }

    @Test
    @DisplayName("原生调用旁边写成文字的另一步：不执行，但告诉模型没做；相同的一步不提（dev-board#2867）")
    void differentTextCallBesideNativeIsReportedNotLost() {
        XmlToolCallParser real = new XmlToolCallParser(toolRegistry);
        when(toolRegistry.hasTool("task_create")).thenReturn(true);
        when(parser.containsToolCall(any())).thenAnswer(inv -> real.containsToolCall(inv.getArgument(0)));
        when(parser.parse(any())).thenAnswer(inv -> real.parse(inv.getArgument(0)));
        ScriptModel model = run("conv-n4", AiMessage.from("<tool_code>task_create(" + CREATE_REAL.arguments() + ")</tool_code>"
                        + "<tool_code>task_create(" + CREATE_GUESSED.arguments() + ")</tool_code>", List.of(CREATE_REAL)),
                AiMessage.from("好"));
        verify(toolRegistry, times(1)).execute(eq("task_create"), any(), any());
        verify(toolRegistry, times(1)).execute(eq("task_create"), eq(CREATE_REAL.arguments()), any());
        List<ChatMessage> second = model.seen.get(1);
        int result = -1;
        for (int i = 0; i < second.size(); i++) if (second.get(i) instanceof ToolExecutionResultMessage) result = i;
        assertTrue(second.get(result - 1) instanceof AiMessage, "原生结果紧跟着那条回复");
        List<String> notes = second.stream().filter(m -> m instanceof UserMessage).map(m -> ((UserMessage) m).singleText())
                .filter(t -> t.contains(AgentOrchestrator.TEXT_CALL_BESIDE_NATIVE)).toList();
        assertEquals(1, notes.size(), second.toString());
        assertTrue(notes.get(0).contains("2026-12-15"), notes.get(0));
        assertTrue(second.indexOf(second.stream().filter(m -> m instanceof UserMessage u
                && u.singleText().contains(AgentOrchestrator.TEXT_CALL_BESIDE_NATIVE)).findFirst().orElseThrow()) > result);
    }

    @Test
    void nativeReadAfterWriteIsNotDeferred() {
        when(toolRegistry.isReadOnlyTool("task_list")).thenReturn(true);
        run("conv-n3", AiMessage.from(List.of(CREATE_REAL, READ_AFTER)), AiMessage.from("好"));
        verify(toolRegistry, times(1)).execute(eq("task_create"), any(), any());
        verify(toolRegistry, times(1)).execute(eq("task_list"), any(), any());
    }
}
