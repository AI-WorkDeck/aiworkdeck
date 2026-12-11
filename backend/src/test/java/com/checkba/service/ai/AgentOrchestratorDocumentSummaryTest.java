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
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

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

/** Real orchestrator + scripted model: document delivery and a bounded chat-only summary. */
class AgentOrchestratorDocumentSummaryTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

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
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("请修改示例信并说明调整"))));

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

    private static AiMessage startStream() {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("stream")
                .name("doc_start_stream").arguments("{}").build()));
    }

    private ScriptModel run(AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        run(model);
        return model;
    }

    private void run(ScriptModel model) {
        run(model, null);
    }

    private String appLanguage;

    private void run(ScriptModel model, AiAgentController.ContextItem active) {
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L); request.setConversationId("doc-summary");
        request.setMessage("请改写信件，并书面说明调整内容"); request.setModel(MODEL);
        if (active != null) request.setActiveContext(active);
        if (appLanguage != null) request.setAppLanguage(appLanguage);
        orchestrator.handleUserMessage(request, 7L);
    }

    private static AiAgentController.ContextItem activeDoc() {
        AiAgentController.ContextItem active = new AiAgentController.ContextItem();
        active.setId("33");
        active.setName("起诉状.docx");
        return active;
    }

    /** Both summary rounds come back empty (rc1, dev-board#2255): DeepSeek-V4-Pro via the awdai gateway. */
    private ScriptModel runEmptySummaries(com.checkba.service.ProjectFileContentService saves) {
        ReflectionTestUtils.setField(orchestrator, "projectFileContentService", saves);
        AiMessage toolOnly = AiMessage.from(List.of(ToolExecutionRequest.builder().id("again")
                .name("doc_start_stream").arguments("{}").build()));
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), toolOnly, AiMessage.from("")));
        run(model, activeDoc());
        return model;
    }

    private String eventText(String type) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++)
            if (type.equals(sseEvents.get(i))) result.append(sseData.get(i));
        return result.toString();
    }

    private String persisted() {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(messageService, org.mockito.Mockito.atLeastOnce())
                .upsertAssistantMessage(any(), any(), any(), any(), captor.capture());
        return captor.getAllValues().get(captor.getAllValues().size() - 1);
    }

    @Test
    void missingSummaryGetsOneToolFreeRoundAndBothPartsPersist() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"), AiMessage.from("<final>调整了开头和结尾。</final>"));
        assertEquals(3, model.calls.get());
        assertFalse(model.seenTools.get(0).isEmpty(), "tool-free assertion needs a non-empty normal tool catalog");
        assertTrue(model.seenTools.get(2).isEmpty());
        assertTrue(eventText("text_delta").contains("调整了开头和结尾"));
        assertTrue(eventText("doc_stream_data").contains("信件正文"));
        assertFalse(eventText("doc_stream_data").contains("调整了"));
        assertTrue(persisted().contains("信件正文"));
        assertTrue(persisted().contains("<final>调整了开头和结尾。</final>"));
        assertEquals(1, sseEvents.stream().filter("doc_stream_end"::equals).count());
        verify(toolRegistry, times(1)).execute(any(), any(), any());
    }

    @Test
    void existingFinalStaysOutOfDocumentAndNeedsNoExtraCall() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。<final>调整了开头。</final>"));
        assertEquals(2, model.calls.get());
        assertFalse(eventText("doc_stream_data").contains("调整了"));
        assertTrue(eventText("text_delta").contains("调整了"));
    }

    @Test
    void plainTextSummaryIsWrappedForChat() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"), AiMessage.from("调整了开头和结尾。"));
        assertEquals(3, model.calls.get());
        assertTrue(persisted().contains("<final>调整了开头和结尾。</final>"));
    }

    @Test
    void noBodyNeverAsksForSummary() {
        ScriptModel model = run(startStream(), AiMessage.from("<thinking>隐藏正文</thinking>"),
                AiMessage.from("<thinking>隐藏正文</thinking>"));
        assertEquals(3, model.calls.get(), "one quiet retry, then the real error; never a summary round");
        assertFalse(eventText("doc_stream_data").contains("隐藏正文"));
        assertTrue(eventText("error").contains("内容没能写进文档"));
    }

    // dev-board#2238：流式轮一个字正文都没写进文档——第一次悄悄重来一轮，第二次是真错误、结束本轮
    @Test
    void emptyStreamRoundRetriesQuietlyOnceAndTheRetryWritesTheBody() {
        ScriptModel model = run(startStream(), startStream(), AiMessage.from("信件正文。"),
                AiMessage.from("<final>写好了。</final>"));
        assertEquals(4, model.calls.get());
        List<ChatMessage> retryInput = model.seenMessages.get(2);
        assertTrue(((UserMessage) retryInput.get(retryInput.size() - 1)).singleText().contains("没有任何正文写进文档"));
        verify(toolRegistry, times(1)).execute(any(), any(), any()); // the empty round's tool call never runs
        assertTrue(eventText("doc_stream_data").contains("信件正文"));
        assertEquals(1, sseEvents.stream().filter("doc_stream_end"::equals).count(), "no failure notice for the retried round");
        assertFalse(sseEvents.contains("error"));
        assertTrue(eventText("text_delta").contains("写好了"));
    }

    @Test
    void secondEmptyStreamRoundEndsTheTurnWithARealError() {
        ScriptModel model = run(startStream(), startStream(), startStream());
        assertEquals(3, model.calls.get(), "no third chance and no improvised insert-tool fallback");
        verify(toolRegistry, times(1)).execute(any(), any(), any());
        assertTrue(eventText("error").contains("内容没能写进文档"));
        assertEquals(1, sseEvents.stream().filter("doc_stream_end"::equals).count());
        assertTrue(eventText("doc_stream_end").contains("false"));
        assertFalse(streaming.get());
    }
    @Test
    void summaryNativeToolIsNotExecutedOrPersistedAsACall() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"), startStream(), startStream());
        assertEquals(4, model.calls.get(), "one tool-free retry, then the honest notice");
        assertTrue(model.seenTools.get(3).isEmpty());
        verify(toolRegistry, times(1)).execute(any(), any(), any());
        assertTrue(persisted().contains("AI 没有生成修改说明"));
    }

    @Test
    void summaryXmlToolAndArtifactNeverExecute() {
        AiMessage xmlCall = AiMessage.from(
                "<tool_code>doc_start_stream()</tool_code><artifact type=\"implementation_plan\">重写</artifact>");
        run(startStream(), AiMessage.from("信件正文。"), xmlCall, xmlCall);
        verify(toolRegistry, times(1)).execute(any(), any(), any());
        assertTrue(persisted().contains("AI 没有生成修改说明"));
        assertFalse(eventText("text_delta").contains("重写"));
        assertFalse(eventText("bubble_end").contains("awaiting_approval"));
    }

    @Test
    void dsmlSummaryRetriesOnceWithoutToolsThenShowsTheRealSummary() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"),
                AiMessage.from(DsmlToolCallsTest.RECORDED), AiMessage.from("<final>调整了开头和结尾。</final>"));
        assertEquals(4, model.calls.get());
        assertTrue(model.seenTools.get(3).isEmpty(), "the retry is tool-free too");
        List<ChatMessage> retryInput = model.seenMessages.get(3);
        assertTrue(((UserMessage) retryInput.get(retryInput.size() - 1)).singleText().contains("刚才的工具调用没有执行"));
        assertTrue(eventText("text_delta").contains("调整了开头和结尾"));
        assertTrue(persisted().contains("<final>调整了开头和结尾。</final>"));
        assertFalse(persisted().contains("AI 没有生成修改说明"));
        assertFalse(persisted().contains("DSML"));
        verify(toolRegistry, times(1)).execute(any(), any(), any());
    }

    @Test
    void dsmlTwiceKeepsTheHonestNoticeAndNoMarkup() {
        AiMessage dsml = AiMessage.from(DsmlToolCallsTest.RECORDED);
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"), dsml, dsml);
        assertEquals(4, model.calls.get(), "exactly one retry");
        assertTrue(persisted().contains("AI 没有生成修改说明"));
        assertFalse(persisted().contains("DSML"));
        assertFalse(eventText("text_delta").contains("DSML"));
        verify(toolRegistry, times(1)).execute(any(), any(), any());
    }

    @Test
    void summaryFailureDoesNotRetryOrRepeatDocument() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), AiMessage.from("半句")));
        model.lastError = new java.io.IOException("connection reset");
        run(model);
        assertEquals(3, model.calls.get());
        assertTrue(eventText("error").contains("修改说明生成失败"));
        assertEquals(1, persisted().split("信件正文", -1).length - 1, "error history must retain the document body once");
        assertFalse(eventText("text_delta").contains("半句"));
        verify(toolRegistry, times(1)).execute(any(), any(), any());
    }

    @Test
    void truncatedBodyPausesWithoutRequestingSummary() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文未完")));
        model.finishReason = dev.langchain4j.model.output.FinishReason.LENGTH;
        run(model);
        assertEquals(2, model.calls.get());
        assertTrue(eventText("bubble_end").contains("paused"));
    }

    @Test
    void truncatedSummaryEndsWithHonestNoticeWithoutAnotherRound() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), AiMessage.from("修改了")));
        model.finishReason = dev.langchain4j.model.output.FinishReason.LENGTH;
        run(model);
        assertEquals(3, model.calls.get());
        assertTrue(persisted().contains("AI 没有生成修改说明"));
        assertFalse(eventText("bubble_end").contains("paused"));
    }

    @Test
    void questionWaitsForUserInsteadOfRequestingSummary() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。<question>请确认署名</question>"));
        assertEquals(2, model.calls.get());
        assertTrue(eventText("bubble_end").contains("awaiting_input"));
    }

    @Test
    void approvalWaitsForUserInsteadOfRequestingSummary() {
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。<artifact type=\"implementation_plan\">后续修改计划</artifact>"));
        assertEquals(2, model.calls.get());
        assertTrue(eventText("bubble_end").contains("awaiting_approval"));
    }

    @Test
    void cancellationAfterBodyNeverRequestsSummary() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。")));
        model.beforeCompletion = index -> { if (index == 1) orchestrator.setCancelled("doc-summary"); };
        run(model);
        assertEquals(2, model.calls.get());
        assertTrue(sseEvents.contains("cancelled"));
    }

    @Test
    void summaryOnlyFlagSurvivesRestartSnapshot() {
        AgentOrchestrator.RunGuard original = new AgentOrchestrator.RunGuard("c", "r", 1);
        original.documentSummaryOnly = true;
        original.documentSummaryRetried = true;
        var snapshot = ReflectionTestUtils.invokeMethod(orchestrator, "snapshotRestartGuard", original);
        AgentOrchestrator.RunGuard restored = new AgentOrchestrator.RunGuard("c", "r", 1);
        ReflectionTestUtils.invokeMethod(orchestrator, "restoreRestartGuard", restored, snapshot);
        assertTrue(restored.documentSummaryOnly);
        assertTrue(restored.documentSummaryRetried);
    }

    @Test
    void summaryAccountFailureKeepsBodyAndAccountAction() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), AiMessage.from("半句")));
        model.lastError = new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.CONFLICT, "Credits 不足", "no_credits");
        run(model);
        assertEquals(3, model.calls.get());
        assertTrue(eventText("error").contains("no_credits"));
        assertTrue(persisted().contains("信件正文"));
        assertTrue(persisted().contains("Credits 不足"));
    }


    // dev-board#2255 rc1: an empty summary must not claim the save is unconfirmed when a save followed the last write
    @Test
    void emptySummaryAfterASaveThatFollowedTheWriteSaysSaved() {
        com.checkba.service.ProjectFileContentService saves = mock(com.checkba.service.ProjectFileContentService.class);
        when(saves.lastCompleteSaveAt(33L)).thenAnswer(inv -> System.currentTimeMillis() + 1); // the editor saved after the body
        ScriptModel model = runEmptySummaries(saves);
        assertEquals(4, model.calls.get(), "exactly one retry, no third call");
        String reply = persisted();
        assertTrue(reply.contains("正文已写入《起诉状.docx》，文档已保存"), reply);
        assertTrue(reply.contains("AI 没有生成修改说明"));
        assertFalse(reply.contains("尚未确认"));
        assertFalse(reply.contains("回读"), "never claims a read-back");
    }

    @Test
    void saveBeforeTheLastWriteIsNotConfirmed() {
        com.checkba.service.ProjectFileContentService saves = mock(com.checkba.service.ProjectFileContentService.class);
        long savedEarly = System.currentTimeMillis() - 60_000; // saved, then the turn wrote again
        when(saves.lastCompleteSaveAt(33L)).thenReturn(savedEarly);
        runEmptySummaries(saves);
        String reply = persisted();
        assertTrue(reply.contains("正文已写入《起诉状.docx》，尚未确认文档已保存"), reply);
        assertFalse(reply.contains("，文档已保存"));
    }

    @Test
    void noRecordedSaveOrUnknownFileIsNotConfirmed() {
        com.checkba.service.ProjectFileContentService saves = mock(com.checkba.service.ProjectFileContentService.class);
        when(saves.lastCompleteSaveAt(33L)).thenReturn(null);
        runEmptySummaries(saves);
        assertTrue(persisted().contains("尚未确认文档已保存"));

        setUp(); // no active file id and no save service at all: still "not confirmed", generic document name
        run(startStream(), AiMessage.from("信件正文。"), AiMessage.from(""), AiMessage.from(""));
        assertTrue(persisted().contains("正文已写入当前文档，尚未确认文档已保存"), persisted());
    }

    @Test
    void englishFallbackUsesTheEnglishText() {
        com.checkba.service.ProjectFileContentService saves = mock(com.checkba.service.ProjectFileContentService.class);
        when(saves.lastCompleteSaveAt(33L)).thenAnswer(inv -> System.currentTimeMillis() + 1);
        appLanguage = "en-US";
        runEmptySummaries(saves);
        String reply = persisted();
        assertTrue(reply.contains("The text was written into \u201c起诉状.docx\u201d and the document has been saved."), reply);
    }
}
