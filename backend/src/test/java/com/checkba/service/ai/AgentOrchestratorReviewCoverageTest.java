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
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** dev-board#1902：真实编排器 + 脚本模型，活跃文档被截断时的全文结论闸（3.38 纠正 → 3.75 如实提示）。 */
class AgentOrchestratorReviewCoverageTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    /** 0.92.0 QA 的原话：抽样 + 定向检索后宣称术语前后一致。 */
    private static final String CLAIM = "<final>发现 2 处问题：第999.9条不存在；300万与350万不一致。其余条款术语使用、主体称谓前后一致，未发现其他问题。</final>";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ProjectAiMessageService messageService;
    private ToolRegistry toolRegistry;
    private SkillRouter skillRouter;
    private EditorBridgeService editor;
    private final java.util.concurrent.atomic.AtomicBoolean streaming = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean wrote = new java.util.concurrent.atomic.AtomicBoolean();
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private boolean truncated = true;

    /** 按脚本逐轮吐内容的模型；记录每轮收到的消息栈（断言接回注入用） */
    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        Runnable beforeFirstCompletion;
        java.util.function.IntConsumer beforeCompletion;
        final List<List<ToolSpecification>> seenTools = new ArrayList<>();
        dev.langchain4j.model.output.FinishReason finishReason = dev.langchain4j.model.output.FinishReason.STOP;
        Throwable lastError;
        final List<List<ChatMessage>> seenMessages = new CopyOnWriteArrayList<>();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            int idx = calls.getAndIncrement();
            seenMessages.add(new ArrayList<>(messages));
            if (idx >= script.size()) throw new AssertionError("Unbounded model continuation: " + idx);
            AiMessage msg = script.get(idx);
            if (msg.text() != null && !msg.text().isEmpty()) {
                handler.onNext(msg.text());
            }
            if (idx == 0 && beforeFirstCompletion != null) beforeFirstCompletion.run();
            if (beforeCompletion != null) beforeCompletion.accept(idx);
            if (idx == script.size() - 1 && lastError != null) handler.onError(lastError);
            else handler.onComplete(Response.from(msg, null, idx == script.size() - 1 ? finishReason : dev.langchain4j.model.output.FinishReason.STOP));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            seenTools.add(List.copyOf(tools));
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
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    // 0.92.0 QA：约 300 页合同只装进了前 45356 字
                    if (truncated) ((ContextTurnSink) inv.getArgument(11)).activeDocumentTruncated("长合同-300页.docx", 45356);
                    return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("请全文审查这份合同")));
                });

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name("doc_start_stream").description("stream body").build()));
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = new XmlToolCallParser(toolRegistry);

        editor = mock(EditorBridgeService.class);
        when(editor.isStreamingMode(any())).thenAnswer(inv -> streaming.get());
        when(editor.hasStreamedContent(any())).thenAnswer(inv -> wrote.get());
        doAnswer(inv -> { streaming.set(inv.getArgument(1)); return null; })
                .when(editor).setStreamingMode(any(), org.mockito.ArgumentMatchers.anyBoolean());
        doAnswer(inv -> { if (!inv.getArgument(1, String.class).isBlank()) wrote.set(true); return null; })
                .when(editor).noteStreamContent(any(), any());
        when(toolRegistry.execute(eq("doc_start_stream"), any(), any())).thenAnswer(inv -> {
            streaming.set(true); wrote.set(false);
            return new ToolRegistry.ToolResult("stream started", null, true);
        });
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

    private ScriptModel run(AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L); request.setConversationId("full-review");
        request.setMessage("请全文审查这份合同"); request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private String eventText(String type) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++)
            if (type.equals(sseEvents.get(i))) result.append(sseData.get(i));
        return result.toString();
    }

    private static String lastUserText(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--)
            if (messages.get(i) instanceof UserMessage u) return u.singleText();
        return "";
    }

    @Test
    void truncatedDocumentWithGlobalClaimIsCorrectedOnceThenDisclosedToTheUser() {
        ScriptModel model = run(AiMessage.from(CLAIM), AiMessage.from(CLAIM));
        assertEquals(2, model.calls.get(), "一次纠正，不无限追问");
        String nudge = lastUserText(model.seenMessages.get(1));
        assertTrue(nudge.contains("doc_review_full_text") && nudge.contains("长合同-300页.docx"), nudge);
        assertTrue(eventText("text_delta").contains("没有逐段读完《长合同-300页.docx》"), eventText("text_delta"));
    }

    @Test
    void qualifiedAnswerAfterCorrectionGetsNoNotice() {
        ScriptModel model = run(AiMessage.from(CLAIM),
                AiMessage.from("<final>更正：仅就已审的前 76 条而言术语前后一致；第 77 条以后未审，不能对全文下结论。</final>"));
        assertEquals(2, model.calls.get());
        assertFalse(eventText("text_delta").contains("没有逐段读完"), eventText("text_delta"));
    }

    @Test
    void wholeDocumentInContextNeedsNoCorrection() {
        truncated = false;
        ScriptModel model = run(AiMessage.from(CLAIM));
        assertEquals(1, model.calls.get());
        assertFalse(eventText("text_delta").contains("没有逐段读完"));
    }
}
