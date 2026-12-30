// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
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
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
                UnmarkedFile.in(1L, 33L, "信件.docx"), editor,
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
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

    private String requestMessage = "请改写信件，并书面说明调整内容";

    private void run(ScriptModel model, AiAgentController.ContextItem active) {
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L); request.setConversationId("doc-summary");
        request.setMessage(requestMessage); request.setModel(MODEL);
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
    private ScriptModel runEmptySummaries() {
        AiMessage toolOnly = AiMessage.from(List.of(ToolExecutionRequest.builder().id("again")
                .name("doc_start_stream").arguments("{}").build()));
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), toolOnly, AiMessage.from("")));
        run(model, activeDoc());
        return model;
    }

    /**
     * dev-board#2262 (rig row A-2262-1): the page JSON.parses doc_stream_end. A Map payload went out as
     * "{status=finished, ...}" (String.valueOf), parsed to {}, and the flush receipt was never sent.
     */
    private void streamEndIsJsonWithReceipt() {
        String raw = eventText("doc_stream_end");
        try {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            assertTrue(node.path("wrote").asBoolean(), raw);
            assertEquals("finished", node.path("status").asText(), raw);
            assertTrue(node.has("conversationId") && node.has("receiptId"), raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            fail("doc_stream_end must be JSON the page can parse: " + raw);
        }
    }

    private String eventText(String type) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++)
            if (type.equals(sseEvents.get(i))) result.append(sseData.get(i));
        return result.toString();
    }

    private String persisted() {
        // 最后一次落库（失败提示走带标记的七参重载，dev-board#2320）
        return org.mockito.Mockito.mockingDetails(messageService).getInvocations().stream()
                .filter(inv -> inv.getMethod().getName().equals("upsertAssistantMessage"))
                .map(inv -> (String) inv.getArgument(4))
                .reduce((first, last) -> last).orElseThrow();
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
        streamEndIsJsonWithReceipt();
    }

    @Test
    void summaryReminderAsksForAUserFacingReportWithoutInternalSteps() {
        // dev-board#2255: the old reminder said "not saved or read back", which models echoed to lawyers
        // ("正文生成后尚未回读核验"); the report also drifted into the document's language
        ScriptModel model = run(startStream(), AiMessage.from("信件正文。"), AiMessage.from("<final>调整了开头和结尾。</final>"));
        List<ChatMessage> summaryRound = model.seenMessages.get(2);
        String reminder = ((dev.langchain4j.data.message.UserMessage) summaryRound.get(summaryRound.size() - 1)).singleText();
        assertTrue(reminder.contains("不要说文档已保存"), reminder);
        assertTrue(reminder.contains("用户提问所用的语言"), reminder);
        assertFalse(reminder.contains("不代表已保存或已回读核验"), reminder);
    }

    private static final AtomicInteger CALL_SEQ = new AtomicInteger();
    private static AiMessage toolCall(String name) {
        int n = CALL_SEQ.incrementAndGet();   // distinct arguments: the repeated-identical-call guard stays out of the way
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(name + "-" + n)
                .name(name).arguments("{\"paragraphIndex\":" + n + "}").build()));
    }

    @Test
    void toolEditsEndingWithNoTextGetTheSummaryRound() {
        // dev-board#2413 (A-2255 en-3): edits made with tools, then a final answer with nothing for the user to read
        // thinking only: the user sees nothing (an entirely empty answer is retried as an upstream error instead)
        // (a thinking-only answer first gets the existing one-time protocol nudge; the second one ended the turn blank)
        ScriptModel model = run(toolCall("doc_replace_at_anchor"), AiMessage.from("<thinking>改完了。</thinking>"),
                AiMessage.from("<thinking>还是改完了。</thinking>"), AiMessage.from("<final>改写了第三条的付款期限。</final>"));
        assertEquals(4, model.calls.get());
        assertTrue(model.seenTools.get(3).isEmpty(), "the summary round offers no tools");
        List<ChatMessage> summaryRound = model.seenMessages.get(3);
        String reminder = ((dev.langchain4j.data.message.UserMessage) summaryRound.get(summaryRound.size() - 1)).singleText();
        assertTrue(reminder.contains("文档修改已完成"), reminder);
        assertTrue(eventText("text_delta").contains("改写了第三条的付款期限"));
    }

    @Test
    void toolEditsWithAnAnswerNeedNoExtraRound() {
        ScriptModel model = run(toolCall("doc_replace_at_anchor"), AiMessage.from("已把第三条的付款期限改为 30 日。"));
        assertEquals(2, model.calls.get());
        assertTrue(eventText("text_delta").contains("30 日"));
    }

    @Test
    void readOnlyTurnWithNoTextIsNotASummaryCase() {
        ScriptModel model = run(toolCall("doc_get_document_text"), AiMessage.from("<thinking>读完了。</thinking>"),
                AiMessage.from("<thinking>读完了。</thinking>"));
        assertEquals(3, model.calls.get(), "nothing was edited: no report round after the protocol nudge");
    }

    @Test
    void toolRoundsAfterAStreamedBodyAreCappedBySummaryRound() {
        // dev-board#2413 (A-2255 zh-2): after the body, a model kept re-reading and re-editing for 15 rounds
        List<AiMessage> script = new ArrayList<>();
        script.add(startStream());
        script.add(AiMessage.from("信件正文。", List.of(ToolExecutionRequest.builder().id("r0").name("doc_get_document_text").arguments("{}").build())));
        for (int i = 0; i < 20; i++) script.add(toolCall("doc_get_document_text"));
        ScriptModel model = new ScriptModel(script);
        run(model);
        int firstToolFree = -1;
        for (int i = 2; i < model.seenTools.size(); i++) if (model.seenTools.get(i).isEmpty()) { firstToolFree = i; break; }
        // rounds 0-1: stream start and the body (with a read tool call); then exactly CAP tool rounds; then the summary
        assertEquals(2 + AgentOrchestrator.POST_STREAM_TOOL_ROUND_CAP, firstToolFree,
                "the summary round comes right after the cap of tool rounds: " + model.seenTools.size());
        for (int i = 2; i < firstToolFree; i++) assertFalse(model.seenTools.get(i).isEmpty(), "round " + i + " still offers tools");
        List<ChatMessage> capRound = model.seenMessages.get(firstToolFree);
        String reminder = ((dev.langchain4j.data.message.UserMessage) capRound.get(capRound.size() - 1)).singleText();
        assertTrue(reminder.contains("文档正文生成已结束"), "the cap uses the after-stream reminder: " + reminder);
    }

    @Test
    void aChineseNoteForAnEnglishRequestGetsOneRewriteRound() {
        // dev-board#2435, replayed from A-2255 en-US-1 (master a6d1cf610, run 2)
        requestMessage = ReplyLanguageCheckTest.REQUEST_EN;
        appLanguage = "en-US";
        ScriptModel model = run(AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"),
                AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_EN_REPLAY + "</final>"));
        assertEquals(2, model.calls.get());
        assertTrue(model.seenTools.get(1).isEmpty(), "the rewrite round offers no tools");
        List<ChatMessage> rewrite = model.seenMessages.get(1);
        String reminder = ((dev.langchain4j.data.message.UserMessage) rewrite.get(rewrite.size() - 1)).singleText();
        assertTrue(reminder.contains("language of the user's request"), reminder);
        assertTrue(eventText("text_delta").contains("drafted into the blank document"), eventText("text_delta"));
        assertTrue(persisted().contains(ReplyLanguageCheckTest.NOTE_ZH_REPLAY) && persisted().contains("PRC Civil Code"),
                "both notes stay in the history: " + persisted());
        assertFalse(persisted().contains("未能生成") || persisted().contains("did not produce a summary"), "no fallback text");
    }

    @Test
    void aChineseNoteForAnEnglishRequestIsRewrittenInEnglishInAChineseInterface() {
        requestMessage = ReplyLanguageCheckTest.REQUEST_EN;
        appLanguage = "zh-CN";
        ScriptModel model = run(AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"),
                AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_EN_REPLAY + "</final>"));
        assertEquals(2, model.calls.get(), "one extra request in a zh-CN interface");
        assertTrue(model.seenTools.get(1).isEmpty(), "the rewrite round offers no tools");
        List<ChatMessage> rewrite = model.seenMessages.get(1);
        String reminder = ((dev.langchain4j.data.message.UserMessage) rewrite.get(rewrite.size() - 1)).singleText();
        assertTrue(reminder.contains("in English, the language of the user's request"), reminder);
        assertTrue(reminder.contains("not the app language"), reminder);
        assertTrue(eventText("text_delta").contains("drafted into the blank document"), eventText("text_delta"));
    }

    @Test
    void theRewriteIsTheOnlyExtraRequestEvenWhenItAnswersWithATool() {
        requestMessage = ReplyLanguageCheckTest.REQUEST_EN;
        appLanguage = "zh-CN";
        ScriptModel model = run(AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"),
                startStream(), AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_EN_REPLAY + "</final>"));
        assertEquals(2, model.calls.get());
        assertTrue(persisted().contains(ReplyLanguageCheckTest.NOTE_ZH_REPLAY), "the first answer stays: " + persisted());
    }

    @Test
    void anEnglishNoteQuotingChineseNamesNeedsNoRewrite() {
        requestMessage = ReplyLanguageCheckTest.REQUEST_EN;
        appLanguage = "en-US";
        ScriptModel model = run(AiMessage.from("<final>The contract between 示范精密制造有限公司 and 样例智能设备有限公司 is drafted "
                + "under the 《中华人民共和国民法典》. Fill in the price and dates before signing.</final>"));
        assertEquals(1, model.calls.get());
    }

    @Test
    void aChineseRequestWithAChineseNoteIsLeftAlone() {
        ScriptModel model = run(AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"));
        assertEquals(1, model.calls.get());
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
    void streamFailingMidBodyStillEndsTheStreamWithJson() {
        // review of #2345: the error path sent a Map too, so the page parsed {} and lost the wrote flag
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文半截")));
        model.lastError = new java.io.IOException("connection reset");
        run(model);
        assertEquals(1, sseEvents.stream().filter("doc_stream_end"::equals).count(), sseEvents.toString());
        String raw = eventText("doc_stream_end");
        try {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            assertEquals("error", node.path("status").asText(), raw);
            assertTrue(node.has("wrote") && node.get("wrote").isBoolean(), raw);
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            fail("error-path doc_stream_end must be JSON the page can parse: " + raw);
        }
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


    // dev-board#2255 rc1: an unusable summary gets a factual fallback that names the document and never says "saved"
    @Test
    void emptySummaryNamesTheDocumentAndPointsToTheEditorSaveStatus() {
        ScriptModel model = runEmptySummaries();
        assertEquals(4, model.calls.get(), "exactly one retry, no third call");
        String reply = persisted();
        assertTrue(reply.contains("<final>正文已发往《起诉状.docx》。AI 没有生成修改说明，请浏览全文核对；保存情况以编辑器显示的状态为准。</final>"), reply);
        assertFalse(reply.contains("已保存"), "never claims the save");
        assertFalse(reply.contains("回读"), "never claims a read-back");
    }

    @Test
    void noActiveFileUsesTheGenericDocumentName() {
        run(startStream(), AiMessage.from("信件正文。"), AiMessage.from(""), AiMessage.from(""));
        assertTrue(persisted().contains("正文已发往当前文档。"), persisted());
    }

    @Test
    void englishFallbackUsesTheEnglishText() {
        appLanguage = "en-US";
        runEmptySummaries();
        String reply = persisted();
        assertTrue(reply.contains("The text was sent to \u201c起诉状.docx\u201d. The AI did not produce a summary"), reply);
        assertFalse(reply.contains("has been saved"));
    }

    // dev-board#2262 (option A): "saved" only when a complete save of the written document, from the same editor
    // session, has an edit generation at least as high as the receipt of the turn's last write.
    private com.checkba.service.ProjectFileContentService savesWith(EditorBridgeService.WriteMark mark) {
        var saves = com.checkba.service.ContentServiceTestSupport.create(
                mock(com.checkba.repository.ProjectFileRepository.class), mock(com.checkba.storage.StorageServiceFactory.class),
                mock(com.checkba.service.ProjectMemberService.class), mock(com.checkba.service.ProjectFileAccessService.class),
                mock(com.checkba.storage.ProjectStorageResolver.class), mock(com.checkba.version.WorkSessionService.class));
        orchestrator.setFileContentService(saves);
        when(editor.lastWriteMark(any())).thenReturn(mark);
        when(editor.mayStillProveWrite(any())).thenAnswer(inv -> mark != null && mark.known());
        when(editor.isEditorConnected(any())).thenAnswer(inv -> connected.get());
        orchestrator.summarySaveWaitMs = 150; // the real 20 s wait, shortened
        orchestrator.summarySaveWaitPollMs = 10;
        return saves;
    }

    private final java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean(true);

    private static void later(long ms, Runnable action) {
        Thread t = new Thread(() -> {
            try { Thread.sleep(ms); } catch (InterruptedException e) { return; }
            action.run();
        });
        t.setDaemon(true);
        t.start();
    }

    // Bounded wait (product decision): a covering save that lands while the fallback waits still gives "saved".
    @Test
    void saveLandingDuringTheWaitSaysSaved() {
        var saves = savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L));
        orchestrator.summarySaveWaitMs = 10_000;
        saves.recordSavedEditGen(33L, "doc-a", 4L); // the mid-stream export landed first (M1)
        later(100, () -> saves.recordSavedEditGen(33L, "doc-a", 5L));
        long start = System.nanoTime();
        runEmptySummaries();
        assertTrue(persisted().contains(SAVED_ZH), persisted());
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "ends as soon as the save lands");
    }

    @Test
    void theSaveWaitIsShownToThePageAndClearedAfter() {
        // dev-board#2407: up to 20 s of silence before the fallback text; the page shows a status line meanwhile
        var saves = savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L));
        orchestrator.summarySaveWaitMs = 10_000;
        later(100, () -> saves.recordSavedEditGen(33L, "doc-a", 5L));
        runEmptySummaries();
        List<String> waits = new ArrayList<>();
        for (int i = 0; i < sseEvents.size(); i++) if ("save_wait".equals(sseEvents.get(i))) waits.add(sseData.get(i));
        assertEquals(List.of("{\"waiting\":true}", "{\"waiting\":false}"), waits);
        int on = sseEvents.indexOf("save_wait"), end = sseEvents.lastIndexOf("bubble_end");
        assertTrue(on >= 0 && sseEvents.lastIndexOf("save_wait") < end, "cleared before the turn ends: " + sseEvents);
    }

    @Test
    void anAlreadyCoveringSaveNeedsNoWaitAndNoStatus() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(33L, "doc-a", 5L);
        runEmptySummaries();
        assertFalse(sseEvents.contains("save_wait"), sseEvents.toString());
        assertTrue(persisted().contains(SAVED_ZH), persisted());
    }

    @Test
    void noCoveringSaveWithinTheWaitStaysNeutral() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(33L, "doc-a", 4L);
        long start = System.nanoTime();
        runEmptySummaries();
        assertTrue(System.nanoTime() - start >= 150_000_000L, "waited the whole bound");
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
    }

    @Test
    void stopSteeringOrALostPageEndsTheWaitAtOnce() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L));
        orchestrator.summarySaveWaitMs = 10_000;
        AgentInboxService inbox = mock(AgentInboxService.class);
        var steering = new java.util.concurrent.atomic.AtomicBoolean();
        when(inbox.hasPendingSteering(any(), anyBoolean())).thenAnswer(inv -> steering.get());
        orchestrator.setInboxService(inbox);
        java.util.List<Runnable> enders = List.of(
                () -> orchestrator.setCancelled("doc-summary"),
                () -> steering.set(true),
                () -> connected.set(false));
        for (Runnable end : enders) {
            steering.set(false); connected.set(true);
            later(100, end);
            long start = System.nanoTime();
            runEmptySummaries();
            assertTrue(System.nanoTime() - start < 5_000_000_000L, "the wait ended early");
            assertFalse(persisted().contains("文档已保存"), persisted());
        }
    }

    // An old editor (no generation) or a failed flush receipt can never prove a save: no wait at all.
    @Test
    void unprovableReceiptDoesNotWait() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", null, null));
        orchestrator.summarySaveWaitMs = 10_000;
        long start = System.nanoTime();
        runEmptySummaries();
        assertTrue(System.nanoTime() - start < 2_000_000_000L);
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
    }

    // PR #2950 复核必改 1：逐字写进文档的正文没写完整，每一条正常收尾都要如实说，刷新后还看得到
    private static final String NOT_FULLY_WRITTEN = "没有完整写进文档";

    private static AiMessage bodyWithTool() {
        return AiMessage.from("信件正文。", List.of(ToolExecutionRequest.builder().id("fmt")
                .name("doc_apply_standard_format").arguments("{}").build()));
    }

    private static AiMessage xmlStreamWithBody() {
        return AiMessage.from("<tool_code>doc_start_stream()</tool_code>\n信件正文。");
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> normalEndings() {
        AiMessage body = AiMessage.from("信件正文。"), done = AiMessage.from("<final>已写好。</final>");
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("汇报轮", List.of(startStream(), body, done), "finished"),
                org.junit.jupiter.params.provider.Arguments.of("同一轮带 final",
                        List.of(startStream(), AiMessage.from("信件正文。\n<final>已写好。</final>")), "finished"),
                org.junit.jupiter.params.provider.Arguments.of("写完又调工具", List.of(startStream(), bodyWithTool(), done), "finished"),
                org.junit.jupiter.params.provider.Arguments.of("XML 兜底", List.of(xmlStreamWithBody(), done), "finished"),
                org.junit.jupiter.params.provider.Arguments.of("停下来反问",
                        List.of(startStream(), AiMessage.from("信件正文。<question>请确认署名</question>")), "awaiting_input"),
                org.junit.jupiter.params.provider.Arguments.of("停下来等审批",
                        List.of(startStream(), AiMessage.from("信件正文。<artifact type=\"implementation_plan\">计划</artifact>")), "awaiting_approval"));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("normalEndings")
    void everyNormalEndingSaysWhenTheStreamedTextWasNotFullyWritten(String name, List<AiMessage> script, String status) {
        when(editor.streamWriteOutcome(any())).thenReturn(EditorBridgeService.StreamWrite.INCOMPLETE);
        run(new ScriptModel(script));
        saidOnceEverywhere();
        assertTrue(eventText("bubble_end").contains(status), eventText("bubble_end"));
    }

    @Test
    void anAnswerCutOffByTheLengthLimitAlsoSaysTheTextWasNotFullyWritten() {
        when(editor.streamWriteOutcome(any())).thenReturn(EditorBridgeService.StreamWrite.INCOMPLETE);
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文未完")));
        model.finishReason = dev.langchain4j.model.output.FinishReason.LENGTH;
        run(model);
        saidOnceEverywhere();
        assertTrue(eventText("bubble_end").contains("paused"));
    }

    @Test
    void theRewriteInAnotherLanguageKeepsTheNoticeThatTheTextWasNotFullyWritten() {
        requestMessage = ReplyLanguageCheckTest.REQUEST_EN;
        appLanguage = "en-US";
        when(editor.streamWriteOutcome(any())).thenReturn(EditorBridgeService.StreamWrite.INCOMPLETE);
        ScriptModel model = run(startStream(), AiMessage.from("Letter body.\n<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"),
                AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_EN_REPLAY + "</final>"));
        assertEquals(3, model.calls.get(), "body with a note, then the rewrite");
        assertTrue(persisted().contains("PRC Civil Code"), persisted());
        saidOnceEverywhere("was not fully written to the document");
    }

    @Test
    void aFullyWrittenTextAddsNothing() {
        when(editor.streamWriteOutcome(any())).thenReturn(EditorBridgeService.StreamWrite.WRITTEN);
        run(startStream(), AiMessage.from("信件正文。\n<final>已写好。</final>"));
        assertFalse(persisted().contains("EDITOR_NOT_EXECUTED") || persisted().contains(NOT_FULLY_WRITTEN), persisted());
    }

    /** 回答里说一次；步骤卡上那一步标成没写入（界面的角标和文件卡都从它来）；对话里和落库的都有。 */
    private void saidOnceEverywhere() { saidOnceEverywhere(NOT_FULLY_WRITTEN); }

    private void saidOnceEverywhere(String notice) {
        for (String text : List.of(eventText("text_delta"), persisted())) {
            assertEquals(1, AgentOrchestrator.userVisibleText(text.replace("\\\"", "\"").replace("\\n", "\n"))
                    .split(notice, -1).length - 1, text);
            assertTrue(text.contains("FAILURE") && text.contains("EDITOR_NOT_EXECUTED"), text);
        }
    }

    private static final String SAVED_ZH = "<final>正文已写入《起诉状.docx》，文档已保存。AI 没有生成修改说明，请浏览全文核对。</final>";
    private static final String NEUTRAL_ZH = "<final>正文已发往《起诉状.docx》。AI 没有生成修改说明，请浏览全文核对；保存情况以编辑器显示的状态为准。</final>";

    @Test
    void saveCoveringTheLastWriteSaysSaved() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(33L, "doc-a", 5L);
        runEmptySummaries();
        assertTrue(persisted().contains(SAVED_ZH), persisted());
    }

    // M1: the save landed after the stream ended, but it was exported before the last write (generation 4 < 5)
    @Test
    void saveExportedBeforeTheLastWriteIsNotSaved() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(33L, "doc-a", 4L);
        runEmptySummaries();
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
        assertFalse(persisted().contains("已保存"));
    }

    @Test
    void saveOfAnotherOpenDocumentIsNotSaved() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(34L, "doc-a", 9L);
        runEmptySummaries();
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
    }

    // An editor restart or reload starts a new session; its old, higher number must not count.
    @Test
    void saveFromAnEarlierEditorSessionIsNotSaved() {
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-new", 5L)).recordSavedEditGen(33L, "doc-old", 100L);
        runEmptySummaries();
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
    }

    // An old editor sends no generation (or the flush receipt failed / never came): keep the neutral wording.
    @Test
    void noReceiptGenerationKeepsTheNeutralWording() {
        var saves = savesWith(new EditorBridgeService.WriteMark("rcpt", null, null));
        saves.recordSavedEditGen(33L, "doc-a", 9L);
        runEmptySummaries();
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
        when(editor.lastWriteMark(any())).thenReturn(null);
        runEmptySummaries();
        assertTrue(persisted().contains(NEUTRAL_ZH), persisted());
    }

    @Test
    void savedTextExistsInAllLocalesAndNamesTheDocument() {
        assertEquals(AgentOrchestrator.SUMMARY_FALLBACK.keySet(), AgentOrchestrator.SUMMARY_FALLBACK_SAVED.keySet());
        AgentOrchestrator.SUMMARY_FALLBACK_SAVED.forEach((locale, text) -> assertTrue(text.contains("{doc}"), locale));
        appLanguage = "en-US";
        savesWith(new EditorBridgeService.WriteMark("rcpt", "doc-a", 5L)).recordSavedEditGen(33L, "doc-a", 6L);
        runEmptySummaries();
        assertTrue(persisted().contains("The text was written into \u201c起诉状.docx\u201d and the document has been saved."), persisted());
    }

    // Option B: whatever the locale, the fallback states no save result; 20 locales, each names the document
    @Test
    void fallbackNeverSaysSavedInAnyLocale() {
        assertEquals(20, AgentOrchestrator.SUMMARY_FALLBACK.size());
        java.util.List<String> savedClaims = List.of("已保存", "已儲存", "保存されました", "저장되었", "has been saved",
                "was saved", "is saved", "enregistré", "gespeichert", "guardado.", "foi salvo", "salvato.", "сохранён",
                "disimpan", "tersimpan", "đã được lưu", "kaydedildi", "opgeslagen.", "αποθηκεύτηκε", "บันทึกแล้ว",
                "सहेज लिया", "حُفظ");
        AgentOrchestrator.SUMMARY_FALLBACK.forEach((locale, text) -> {
            assertTrue(text.contains("{doc}"), locale);
            savedClaims.forEach(claim -> assertFalse(text.contains(claim), locale + " claims a save: " + claim));
        });
    }

    // dev-board#2281: the summary round ends without an answer (the transport reports that as an error)
    @Test
    void summaryStreamWithoutAnAnswerKeepsTheFactualFallbackInsteadOfAnError() {
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), AiMessage.from("")));
        model.lastError = new OpenRouterStreamingChatModel.EmptyResponseException(null);
        run(model, activeDoc());
        assertEquals(3, model.calls.get());
        assertFalse(sseEvents.contains("error"), sseEvents.toString());
        String fallback = "正文已发往《起诉状.docx》。AI 没有生成修改说明，请浏览全文核对";
        assertTrue(eventText("text_delta").contains(fallback), eventText("text_delta"));
        assertTrue(persisted().contains(fallback), persisted());
        assertEquals(1, persisted().split("信件正文", -1).length - 1);
    }

    /** Same, in the second, tool-free summary round. */
    @Test
    void retriedSummaryStreamWithoutAnAnswerKeepsTheFactualFallback() {
        AiMessage toolOnly = AiMessage.from(List.of(ToolExecutionRequest.builder().id("again")
                .name("doc_start_stream").arguments("{}").build()));
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), toolOnly, AiMessage.from("")));
        model.lastError = new OpenRouterStreamingChatModel.EmptyResponseException(null);
        run(model, activeDoc());
        assertEquals(4, model.calls.get());
        assertFalse(sseEvents.contains("error"), sseEvents.toString());
        assertTrue(persisted().contains("AI 没有生成修改说明"), persisted());
    }

    /** The summary round's empty answer waits in the turn executor (as after a real HTTP callback) while the user stops. */
    private List<Runnable> queueTheEmptySummaryThenStop() {
        List<Runnable> queued = new ArrayList<>();
        String thread = Thread.currentThread().getName();
        ScriptModel model = new ScriptModel(List.of(startStream(), AiMessage.from("信件正文。"), AiMessage.from("")));
        model.lastError = new OpenRouterStreamingChatModel.EmptyResponseException(null);
        model.beforeCompletion = index -> {
            if (index != 2) return;
            orchestrator.setTurnExecutor(queued::add);
            Thread.currentThread().setName("OkHttp test");
        };
        try {
            run(model, activeDoc());
        } finally {
            Thread.currentThread().setName(thread);
            orchestrator.setTurnExecutor(null);
        }
        assertEquals(1, queued.size());
        assertEquals(AgentRunStateService.RunStatus.RUNNING, runState.get("doc-summary").status());
        assertTrue(orchestrator.setCancelled("doc-summary"));
        return queued;
    }

    @Test
    void aQueuedEmptySummaryEndsOnceAsCancelled() {
        List<Runnable> queued = queueTheEmptySummaryThenStop();
        queued.forEach(Runnable::run);
        assertEquals(1, queued.size());
        assertEquals(1, sseEvents.stream().filter("cancelled"::equals).count(), sseEvents.toString());
        assertFalse(sseEvents.contains("bubble_end"), sseEvents.toString());
        assertFalse(sseEvents.contains("error"), sseEvents.toString());
        assertEquals(AgentRunStateService.RunStatus.CANCELLED, runState.get("doc-summary").status());
        assertFalse(persisted().contains("AI 没有生成修改说明"), persisted());
    }

    @Test
    void aQueuedEmptySummaryLeavesTheNewerTurnAlone() {
        List<Runnable> queued = queueTheEmptySummaryThenStop();
        List<StreamingResponseHandler<AiMessage>> newer = new ArrayList<>();
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) { newer.add(handler); }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                           StreamingResponseHandler<AiMessage> handler) { newer.add(handler); }
        });
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L); request.setConversationId("doc-summary");
        request.setMessage("你好"); request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        assertEquals(1, newer.size());
        List<String> before = List.copyOf(sseEvents);

        queued.forEach(Runnable::run);

        assertEquals(before, sseEvents, "the older turn sends nothing into the newer one");
        verify(sse, never()).close(any(), org.mockito.ArgumentMatchers.anyLong());
        assertEquals(AgentRunStateService.RunStatus.RUNNING, runState.get("doc-summary").status());
        newer.get(0).onNext("你好，请讲。");
        newer.get(0).onComplete(Response.from(AiMessage.from("你好，请讲。")));
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("doc-summary").status());
        assertTrue(persisted().contains("你好，请讲。"), persisted());
        assertFalse(persisted().contains("信件正文"), persisted());
    }
}
