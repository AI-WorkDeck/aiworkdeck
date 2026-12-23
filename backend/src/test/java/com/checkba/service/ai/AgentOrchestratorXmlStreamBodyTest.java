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
 * XML 兜底的 doc_start_stream 与正文写在同一条回复（dev-board#1971，默认 Qwen 路由实录）：
 * 正文补写进文档并收流，模型被告知不要再写；没有正文时照常等下一轮。
 */
class AgentOrchestratorXmlStreamBodyTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String CALL = "doc_start_stream(fileId=17)";
    private static final String SAME_REPLY = "<process name=\"起草\"><tool_code>" + CALL + "</tool_code></process>\n"
            + "# 律师函\n\n致：虚构精密设备制造有限公司\n\n本所受委托……\n<final>律师函已写入当前文档。</final>";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ToolRegistry toolRegistry;
    private XmlToolCallParser parser;
    private EditorBridgeService editor;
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
        editor = mock(EditorBridgeService.class);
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
                        SystemMessage.from("system"), UserMessage.from("在当前空白文档起草律师函"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
                when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("文档流式写入模式已激活", null, true));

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
                mock(ProjectFileService.class), editor,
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
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("<tool_code>doc_start_stream"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "doc_start_stream", "{\"fileId\":17}", CALL, null)));
        java.util.concurrent.atomic.AtomicBoolean streaming = new java.util.concurrent.atomic.AtomicBoolean();
        when(editor.isStreamingMode(conv)).thenAnswer(inv -> streaming.get());
        doAnswer(inv -> { streaming.set(inv.getArgument(1)); return null; }).when(editor).setStreamingMode(eq(conv), org.mockito.ArgumentMatchers.anyBoolean());
        when(toolRegistry.execute(eq("doc_start_stream"), any(), any())).thenAnswer(inv -> {
            streaming.set(true);
            return new ToolRegistry.ToolResult("文档流式写入模式已激活", null, true);
        });
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conv);
        request.setMessage("在当前空白文档起草律师函");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private String event(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++) if (name.equals(sseEvents.get(i))) sb.append(sseData.get(i));
        return sb.toString();
    }

    @Test
    void bodyWrittenInTheSameReplyGoesIntoTheDocument() {
        ScriptModel model = run("conv-s1", AiMessage.from(SAME_REPLY), AiMessage.from("<final>已起草。</final>"));
        String doc = event("doc_stream_data");
        assertTrue(doc.contains("# 律师函") && doc.contains("本所受委托"), doc);
        assertFalse(doc.contains("已写入当前文档"), "<final> 不进文档：" + doc);
        assertFalse(doc.contains("tool_code"), doc);
        assertTrue(event("doc_stream_end").contains("true"), event("doc_stream_end"));
        assertEquals(1, sseEvents.stream().filter("doc_stream_end"::equals).count(), sseEvents.toString());
        String feedback = model.seen.get(1).toString();
        assertTrue(feedback.contains("Do NOT write it again"), feedback);
    }

    @Test
    void callWithoutBodyStillWaitsForTheNextRound() {
        ScriptModel model = run("conv-s2", AiMessage.from("<process name=\"起草\"><tool_code>" + CALL + "</tool_code></process>"),
                AiMessage.from("# 律师函\n\n正文"));
        assertFalse(model.seen.get(1).toString().contains("Do NOT write it again"));
        assertTrue(event("doc_stream_data").contains("正文"), event("doc_stream_data"));
    }

    /** dev-board#2588：写进文档的正文没有日历注，两条路（同条回复补写、下一轮实时流）都是；对话里的说明照常有。 */
    @Test
    void theDocumentHasNoCalendarNote() {
        String wrong = "2026年12月24日（周三）";
        run("conv-n1", AiMessage.from("<process name=\"起草\"><tool_code>" + CALL + "</tool_code></process>\n# 律师函\n\n请于" + wrong + "前付款。\n"),
                AiMessage.from("<final>已写明" + wrong + "。</final>"));
        assertTrue(event("doc_stream_data").contains("请于" + wrong + "前付款。"), event("doc_stream_data"));
        assertTrue(event("text_delta").contains("已写明" + wrong + "（按日历，2026年12月24日是周四）。"), event("text_delta"));
        run("conv-n2", AiMessage.from("<process name=\"起草\"><tool_code>" + CALL + "</tool_code></process>"), AiMessage.from("# 律师函\n\n请于" + wrong + "前付清。\n"));
        assertTrue(event("doc_stream_data").contains("请于" + wrong + "前付清。"), event("doc_stream_data"));
        assertFalse(event("doc_stream_data").contains("按日历"), event("doc_stream_data"));
    }
}
