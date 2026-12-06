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
 * 同一条文字回复里排在读取/计算之后的写入不执行（dev-board#1982）：实录 deadline_compute ×2 与 task_create ×4
 * 同批，task_create 的日期是在计算结果出来之前猜的（年份错）。写入推迟到模型看过结果再重发。
 */
class AgentOrchestratorXmlBatchWriteAfterReadTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final XmlToolCallParser.ParsedCall COMPUTE = new XmlToolCallParser.ParsedCall(
            "deadline_compute", "{\"startDate\":\"2026-12-01\",\"amount\":90,\"unit\":\"day\"}", "deadline_compute(...)", null);
    private static final XmlToolCallParser.ParsedCall CREATE_GUESSED = new XmlToolCallParser.ParsedCall(
            "task_create", "{\"title\":\"交付设备截止日\",\"dueDate\":\"2026-03-02\"}", "task_create(guessed)", null);
    private static final XmlToolCallParser.ParsedCall CREATE_REAL = new XmlToolCallParser.ParsedCall(
            "task_create", "{\"title\":\"交付设备截止日\",\"dueDate\":\"2027-03-01\"}", "task_create(real)", null);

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
                        SystemMessage.from("system"), UserMessage.from("把合同的关键期限加进本案日程"))));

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
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conv, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conv);
        request.setMessage("把合同的关键期限加进本案日程");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    @Test
    void writeAfterReadInTheSameReplyIsDeferredUntilResultsAreSeen() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("<tool_code>"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> {
            String c = String.valueOf((Object) inv.getArgument(0));
            return c.contains("BATCH") ? List.of(COMPUTE, CREATE_GUESSED) : List.of(CREATE_REAL);
        });
        ScriptModel model = run("conv-b1",
                AiMessage.from("<tool_code>BATCH</tool_code>"),
                AiMessage.from("<tool_code>AFTER</tool_code>"),
                AiMessage.from("<final>已加入日程。</final>"));
        verify(toolRegistry, times(1)).execute(eq("deadline_compute"), any(), any());
        verify(toolRegistry, never()).execute(eq("task_create"), eq(CREATE_GUESSED.argsJson()), any());
        verify(toolRegistry, times(1)).execute(eq("task_create"), eq(CREATE_REAL.argsJson()), any());
        assertTrue(model.seen.get(1).toString().contains("Not executed: this call was written in the same reply"),
                model.seen.get(1).toString());
    }

    @Test
    void writesWithoutAnEarlierReadStillRunTogether() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("<tool_code>"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(CREATE_REAL, CREATE_GUESSED));
        run("conv-b2", AiMessage.from("<tool_code>WRITES</tool_code>"), AiMessage.from("<final>好</final>"));
        verify(toolRegistry, times(2)).execute(eq("task_create"), any(), any());
    }
}
