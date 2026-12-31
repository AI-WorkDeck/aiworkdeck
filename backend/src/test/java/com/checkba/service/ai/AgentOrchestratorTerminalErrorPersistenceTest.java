// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 终止 catch 块的落库：用户消息已经落了，助手侧不补一条，刷新页面后这一轮就只剩用户
 * 自己的问题——看起来像 AI 完全没理他，而不是出过错。
 *
 * <p>守三条：AccountException（未分配 AI 额度这类，新用户最常撞）与兜底 Exception，
 * 各自都必须落一条 ASSISTANT，且内容与 SSE 推出去的是同一串；再加上流式传输出错这一条
 * ——它要连<b>本轮已经执行过的工具</b>一起落（与取消那条路同源的缺陷，见 D-01）。
 */
class AgentOrchestratorTerminalErrorPersistenceTest {

    private static final String MODEL = "anthropic/claude-sonnet-5";

    private ChatModelFactory chatModelFactory;
    private ProjectAiMessageService messageService;
    private AgentRunStateService runState;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private SseEmitterService sse;
    private ContextAssemblerService assembler;
    private AiFailoverProperties failover;

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        sseEvents = new CopyOnWriteArrayList<>();
        sseData = new CopyOnWriteArrayList<>();
        sse = mock(SseEmitterService.class);
        org.mockito.Mockito.doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        messageService = mock(ProjectAiMessageService.class);
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        // 返回 2 条：跳过首轮标题生成的异步分支，本用例只关心终止路径
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("整理一下这份合同"))));

        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        rebuildOrchestratorWith(toolRegistry);
    }

    /** 只有工具注册表因用例而异，其余依赖与 setUp 完全一致。 */
    private void rebuildOrchestratorWith(ToolRegistry toolRegistry) {
        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiFailoverProperties failoverProperties = failover = new AiFailoverProperties();
        failoverProperties.setModels(List.of());
        AiContextProperties contextProperties = new AiContextProperties();
        RunLoopCompactor compactor =
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties));

        runState = new AgentRunStateService(mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState, mock(com.checkba.version.WorkSessionService.class),
                failoverProperties, compactor,
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private void run(String conversationId) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("整理一下这份合同");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
    }

    /** 取本轮唯一那条 error 事件的载荷 */
    private String errorPayload() {
        int idx = sseEvents.indexOf("error");
        assertTrue(idx >= 0, "应给用户推了 error 事件：" + sseEvents);
        return sseData.get(idx);
    }

    /** 取落库的那条 ASSISTANT 正文 */
    private String persistedAssistantText(String conversationId) {
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService, times(1)).upsertAssistantMessage(
                eq("1"), eq(7L), eq(conversationId), any(), content.capture());
        return content.getValue();
    }

    /** 落库的失败提示：整条正文里末尾哪一段标成了「只给用户看」（dev-board#2320）。返回 {正文, 提示}。 */
    private String[] persistedNotice(String conversationId) {
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class), notice = ArgumentCaptor.forClass(String.class);
        verify(messageService, times(1)).upsertAssistantMessage(
                eq("1"), eq(7L), eq(conversationId), any(), content.capture(), any(), notice.capture());
        return new String[]{content.getValue(), notice.getValue()};
    }

    @Test
    @DisplayName("未分配 AI 额度：落一条 ASSISTANT，原文即推给用户的中文提示")
    void persistsAssistantMessageOnAccountException() {
        String notice = "请先在官网账户页分配 AI 额度";
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenThrow(new AccountException(AccountException.Kind.CONFLICT, notice));

        run("conv-account");

        // 登录后置（dev-board#1046）：账户类失败的 SSE 载荷是 JSON {message, code, kind}，
        // message 仍是原样的中文文案、不加前缀；落库的仍是那句纯文案
        String payload = errorPayload();
        assertEquals(AgentOrchestrator.accountErrorPayload(
                new AccountException(AccountException.Kind.CONFLICT, notice)), payload);
        assertTrue(payload.contains("\"message\":\"" + notice + "\""), "账户类失败原样透出中文文案，不加前缀：" + payload);
        assertTrue(payload.contains("\"code\":1"), "未分配额度不是「需要登录」，不带 4011：" + payload);
        assertArrayEquals(new String[]{notice, notice}, persistedNotice("conv-account"),
                "历史里必须留下这一轮的回应，文案与 SSE 载荷里的 message 一致，并标成只给用户看");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-account").status());
    }

    @Test
    @DisplayName("兜底异常：落一条 ASSISTANT，是用户当场看到的那句，不是 Java 原文")
    void persistsAssistantMessageOnGenericException() {
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenThrow(new RuntimeException("boom"));

        run("conv-generic");

        assertEquals("Internal Error: boom" + AiFailureNotices.tag("unknown"), errorPayload());
        String expected = AiFailureNotices.text("unknown");
        assertArrayEquals(new String[]{expected, expected}, persistedNotice("conv-generic"));
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-generic").status());
    }

    @Test
    @DisplayName("服务器没配模型：当场与历史里都是「还没配置模型、去哪里配」，不是「请重试」（dev-board#2611）")
    void noModelConfiguredSaysSoInsteadOfRetry() {
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenThrow(new ChatModelFactory.ModelNotConfiguredException("no BYOK key"));

        run("conv-no-model");

        assertEquals("Internal Error: no BYOK key" + AiFailureNotices.tag("modelNotConfigured"), errorPayload());
        String expected = AiFailureNotices.text("modelNotConfigured");
        assertTrue(expected.contains("OPENROUTER_API_KEY"), expected);
        assertArrayEquals(new String[]{expected, expected}, persistedNotice("conv-no-model"));
    }

    /** 落库的最后一条 ASSISTANT 正文（有工具的轮次中途还有一次增量保存，所以不能断言只写一次）。 */
    private String lastPersistedAssistantText(String conversationId) {
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService, org.mockito.Mockito.atLeastOnce()).upsertAssistantMessage(
                eq("1"), eq(7L), eq(conversationId), any(), content.capture());
        return content.getValue();
    }

    /**
     * 流式传输出错的终态收尾必须带上执行日志（与取消那条路同源，见 D-01）。
     *
     * <p>病灶：{@code handleStreamErrorTerminal} 给 {@code finishWithError} 硬传了 null
     * executionLog，于是「模型先调了几个工具、然后这一轮流式出错」的收尾把工具过程卡整段丢掉，
     * 刷新后历史里只剩一句错误提示，看不出 AI 到底动过哪些文件。
     *
     * <p>用 400 触发 FATAL：既不退避重试、也不走故障转移（failover 清单本来就是空的），
     * 直接落到终态收尾，是这条路最短的走法。
     */
    @Test
    @DisplayName("流式传输出错：落库的 ASSISTANT 行要含本轮已执行工具的 tool_code 执行日志")
    void streamErrorPersistsTheExecutionLogOfToolsAlreadyRun() {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                dev.langchain4j.agent.tool.ToolSpecification.builder()
                        .name("read_document").description("读文档").build()));
        when(toolRegistry.resolve(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(java.util.Optional.empty());
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("合同正文若干", null, true));
        rebuildOrchestratorWith(toolRegistry);

        // 第一轮调工具，第二轮流式出错
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(
                new StreamingChatLanguageModel() {
                    int calls;
                    @Override
                    public void generate(List<ChatMessage> messages,
                                         dev.langchain4j.model.StreamingResponseHandler
                                                 <dev.langchain4j.data.message.AiMessage> handler) {
                        generate(messages, List.of(), handler);
                    }
                    @Override
                    public void generate(List<ChatMessage> messages,
                                         List<dev.langchain4j.agent.tool.ToolSpecification> tools,
                                         dev.langchain4j.model.StreamingResponseHandler
                                                 <dev.langchain4j.data.message.AiMessage> handler) {
                        if (calls++ == 0) {
                            handler.onComplete(dev.langchain4j.model.output.Response.from(
                                    dev.langchain4j.data.message.AiMessage.from(List.of(
                                            dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                                    .id("1").name("read_document")
                                                    .arguments("{\"fileId\":1}").build()))));
                            return;
                        }
                        handler.onError(new dev.ai4j.openai4j.OpenAiHttpException(400, "bad request"));
                    }
                });

        run("conv-stream-error");

        // 两条断言都打在**同一行**上：整批工具跑完后有一次增量保存会先写下过程卡，
        // 所以分别看两处都「有」是假绿——必须是最终落下的那一行同时带着过程卡与出错标记。
        String saved = lastPersistedAssistantText("conv-stream-error");
        assertTrue(saved.contains("[生成出错，已中断]"),
                "出错轮根本没写最终那一行（partialContent 与 executionLog 都被当成空的）：" + saved);
        assertTrue(saved.contains("<tool_code>read_document"),
                "出错轮的落库丢掉了工具过程卡，历史里只剩一句错误提示，"
                        + "用户看不出 AI 动过哪些文件：" + saved);
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-stream-error").status());
    }

    private static StreamingChatLanguageModel failingWith(Throwable error) {
        return new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages,
                                 dev.langchain4j.model.StreamingResponseHandler
                                         <dev.langchain4j.data.message.AiMessage> handler) {
                handler.onError(error);
            }
            @Override
            public void generate(List<ChatMessage> messages,
                                 List<dev.langchain4j.agent.tool.ToolSpecification> tools,
                                 dev.langchain4j.model.StreamingResponseHandler
                                         <dev.langchain4j.data.message.AiMessage> handler) {
                handler.onError(error);
            }
        };
    }

    /** dev-board#2320：首字前失败，重启后历史里仍要有本地化的失败提示。 */
    private void assertNoticeSaved(String conversationId, int status, String body, String language, String expected) {
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenReturn(failingWith(new dev.ai4j.openai4j.OpenAiHttpException(status, body)));
        com.checkba.service.AppLanguageScope.call(language, () -> {
            run(conversationId);
            return null;
        });
        String saved = persistedNotice(conversationId)[0];
        assertEquals(expected, saved);
        assertEquals("", AiFailureNotices.forModel(saved, AiFailureNotices.mark(persistedNotice(conversationId)[1])), "下一问里模型不该读到它");
        assertEquals(null, AgentOrchestrator.stripInterruptedMarker(saved), "没有正文可接着写，不该出「继续」");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get(conversationId).status());
    }

    @Test
    @DisplayName("首字前失败（零留存拒绝，没有可换的模型）：历史里留下用户当场看到的那句，中英文都不带上游原文与标记（dev-board#2320）")
    void failureBeforeTheFirstTokenKeepsItsNoticeInHistory() {
        String refusal = "{\"error\":{\"message\":\"No endpoints found matching your data policy (Zero data retention)\",\"code\":404}}";
        assertNoticeSaved("conv-zh", 404, refusal, "zh-CN", "> **模型暂时不可用**：请稍后重试，或换一个模型。");
        assertNoticeSaved("conv-en", 404, refusal, "en-US",
                "> **The model is temporarily unavailable.** Try again in a moment, or pick another model.");
    }

    @Test
    @DisplayName("首字前失败（其他原因）：同样留下提示，上游原文不进历史（dev-board#2320）")
    void otherFailuresBeforeTheFirstTokenAlsoKeepANotice() {
        assertNoticeSaved("conv-400", 400, "upstream raw text", "en-US",
                "> That didn't work. Try again; if it keeps happening, send feedback with the details.");
        assertNoticeSaved("conv-gone", 404, "model not found: raw", "en-US",
                "> The selected model is unavailable right now. Try again later, or pick another model below the message box.");
    }

    @Test
    @DisplayName("换模型时才发现账户不可用：这一轮也在历史里留下原因（dev-board#2320 同源路径）")
    void accountFailureDuringFailoverIsSavedToo() {
        String backup = "qwen/qwen3.7-flash", notice = "请先在官网账户页分配 AI 额度";
        failover.setModels(List.of(backup));
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenReturn(failingWith(new dev.ai4j.openai4j.OpenAiHttpException(404, "model not found")));
        when(chatModelFactory.getStreamingChatModel(backup))
                .thenThrow(new AccountException(AccountException.Kind.CONFLICT, notice));

        run("conv-failover-account");

        assertArrayEquals(new String[]{notice, notice}, persistedNotice("conv-failover-account"));
    }

    /** 复核意见 2：选了哪一句由后端定一次，随载荷下发（前端照用），落库的就是同一句。 */
    @Test
    @DisplayName("选哪一句：被拒的 Key、超时、限流、上游故障各是各的，当场与落库同一个键（dev-board#2320）")
    void theSavedNoticeIsTheOneSentLive() {
        var cases = new java.util.LinkedHashMap<String, Throwable>();
        cases.put("modelKeyInvalid", new dev.ai4j.openai4j.OpenAiHttpException(401, "{\"error\":{\"message\":\"Incorrect API key provided\"}}"));
        cases.put("rateLimited", new dev.ai4j.openai4j.OpenAiHttpException(429, "{\"error\":{\"message\":\"Provider returned error\"}}"));
        cases.put("serverError", new dev.ai4j.openai4j.OpenAiHttpException(500, "Internal error"));
        cases.put("maybeProcessed", new dev.ai4j.openai4j.OpenAiHttpException(502, "Bad gateway"));
        cases.put("timeout", new RuntimeException("The operation timed out"));
        cases.put("modelUnavailable", new dev.ai4j.openai4j.OpenAiHttpException(404, "gone"));
        cases.put("networkUnreachable", new java.net.UnknownHostException("openrouter.ai"));
        cases.put("unknown", new dev.ai4j.openai4j.OpenAiHttpException(400, "upstream raw text"));
        cases.forEach((key, error) -> {
            assertEquals(key, AiFailureNotices.keyFor(null, error));
            assertEquals(key, AiFailureNotices.keyFor(LlmErrorClassifier.classify(error), error));
        });
        // 审查 2317-r2 #6：限流/模型不可用但异常链是断网形态，载荷会补网络标记，落库也得是网络那句
        Throwable viaNetwork = new RuntimeException("429", new java.net.ConnectException("refused"));
        assertEquals("networkUnreachable", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.RATE_LIMITED, viaNetwork));
        assertEquals("networkUnreachable", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, viaNetwork));

        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(failingWith(cases.get("modelKeyInvalid")));
        run("conv-key");
        assertTrue(errorPayload().endsWith(AiFailureNotices.tag("modelKeyInvalid")), errorPayload());
        assertEquals(AiFailureNotices.text("modelKeyInvalid"), persistedNotice("conv-key")[0]);
    }

    /** 续写一条中途断开的回答（X39）：最后一行是带中断标记的半截回答。 */
    private void runContinuation(String conversationId) {
        runContinuation(conversationId, "前半段正文。\n\n[生成出错，已中断]", null);
    }

    /** @param displayContent 那一行落库的 displayContent（上次续写失败留下的提示标记），没有为 null */
    private void runContinuation(String conversationId, String lastAnswer, String displayContent) {
        when(messageService.listHistoryForAssembly(conversationId)).thenReturn(List.of(
                new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(5L, "USER", "写一份备忘录", 0L),
                new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(9L, "ASSISTANT",
                        lastAnswer, 0L, displayContent)));
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("continue");
        request.setModel(MODEL);
        request.setContinueTurn(true);
        orchestrator.handleUserMessage(request, 7L);
    }

    private void assertHalfAnswerKept(String conversationId, String notice) {
        String[] saved = persistedNotice(conversationId);
        assertEquals("前半段正文。" + notice + "\n\n[生成出错，已中断]", saved[0],
                "续写失败不能把已写的半段换成一句提示；末尾仍是中断标记，这条回答还能再「继续」（R2-1）");
        assertEquals(notice, saved[1]);
        assertEquals("前半段正文。\n\n[生成出错，已中断]", AiFailureNotices.forModel(saved[0], AiFailureNotices.mark(saved[1])),
                "模型读到的是原来那半段加中断标记，与普通中断的回答一样，不含提示");
        assertTrue(orchestrator.canContinue(conversationIdWithRow(conversationId, saved)), "后端仍允许续写这一条");
    }

    /** 把刚落库的那一行当作会话最后一行，返回会话 id（canContinue 读的就是它）。 */
    private String conversationIdWithRow(String conversationId, String[] saved) {
        when(messageService.listHistoryForAssembly(conversationId)).thenReturn(List.of(
                new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(5L, "USER", "写一份备忘录", 0L),
                new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(9L, "ASSISTANT",
                        saved[0], 0L, AiFailureNotices.mark(saved[1]))));
        return conversationId;
    }

    /** 充值后再点「继续」：提示与中断标记都不留在回答里，半段只出现一次，后半段接在后面（R2-1）。 */
    private void assertSecondContinueSucceeds(String conversationId, String notice) {
        String[] saved = persistedNotice(conversationId);
        org.mockito.Mockito.doReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages,
                                 dev.langchain4j.model.StreamingResponseHandler<dev.langchain4j.data.message.AiMessage> handler) {
                handler.onNext("后半段。");
                handler.onComplete(dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("后半段。")));
            }
            @Override
            public void generate(List<ChatMessage> messages, List<dev.langchain4j.agent.tool.ToolSpecification> tools,
                                 dev.langchain4j.model.StreamingResponseHandler<dev.langchain4j.data.message.AiMessage> handler) {
                generate(messages, handler);
            }
        }).when(chatModelFactory).getStreamingChatModel(MODEL);
        sseEvents.clear();
        org.mockito.Mockito.clearInvocations(messageService);
        runContinuation(conversationId, saved[0], AiFailureNotices.mark(saved[1]));

        assertFalse(sseEvents.contains("error"), "second continue should succeed: " + sseEvents + " " + sseData);
        ArgumentCaptor<String> contents = ArgumentCaptor.forClass(String.class);
        verify(messageService, org.mockito.Mockito.atLeastOnce()).upsertAssistantMessage(
                eq("1"), eq(7L), eq(conversationId), eq(9L), contents.capture());
        assertEquals("前半段正文。", contents.getAllValues().get(0), "续写开始时这一行先还原成干净的半段（提示与标记都去掉）");
        String last = contents.getAllValues().get(contents.getAllValues().size() - 1);
        assertTrue(last.startsWith("前半段正文。") && last.contains("后半段。"), last);
        assertEquals(last.indexOf("前半段正文。"), last.lastIndexOf("前半段正文。"), "半段不重复：" + last);
        assertFalse(last.contains(notice) || last.contains("已中断"), "旧提示与中断标记不留在回答里：" + last);
    }

    @Test
    @DisplayName("审查 2317-r2 #2：续写时账户/额度失败，半截回答保留、提示接在后面")
    void failedContinuationKeepsTheHalfWrittenAnswerOnAccountError() {
        String notice = "账户 Credits 余额不足，请充值后重试";
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenThrow(new AccountException(AccountException.Kind.CONFLICT, notice));
        runContinuation("conv-continue-account");
        assertHalfAnswerKept("conv-continue-account", notice);
        assertSecondContinueSucceeds("conv-continue-account", notice);
    }

    @Test
    @DisplayName("审查 2317-r2 #2：续写时兜底异常，半截回答保留、提示接在后面")
    void failedContinuationKeepsTheHalfWrittenAnswerOnGenericError() {
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenThrow(new RuntimeException("boom"));
        runContinuation("conv-continue-generic");
        assertHalfAnswerKept("conv-continue-generic", AiFailureNotices.text("unknown"));
        assertSecondContinueSucceeds("conv-continue-generic", AiFailureNotices.text("unknown"));
    }

    @Test
    @DisplayName("审查 2317-r2 #2：续写时云端额度在流式里用完，半截回答保留、提示接在后面")
    void failedContinuationKeepsTheHalfWrittenAnswerWhenCloudCreditRunsOut() {
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenReturn(failingWith(new dev.ai4j.openai4j.OpenAiHttpException(402, "insufficient credits")));
        String notice = com.checkba.service.AppLanguageScope.call("zh-CN", () -> {
            runContinuation("conv-continue-credit");
            return "账户余额已用完，已在此停止。余额不够的这一步没有扣费，之前完成的步骤计入本轮费用。请充值后重试";
        });
        assertHalfAnswerKept("conv-continue-credit", notice);
    }

    @Test
    @DisplayName("审查 2317 R3-1：每个应用语言写下的中断标记都认得——可续写、提示能去掉、取消与进程中断标记也一样")
    void everyLocalesInterruptedMarkerIsRecognised() {
        for (com.checkba.util.AppLocale locale : com.checkba.util.AppLocale.values()) {
            com.checkba.service.AppLanguageScope.call(locale.code(), () -> {
                String notice = AiFailureNotices.text("unknown");
                String row = "前半段正文。" + notice + AgentOrchestrator.errorInterruptedTail(); // 生产写法
                assertTrue(AgentOrchestrator.stripInterruptedMarker(row) != null, locale + ": " + row);
                String conv = "conv-marker-" + locale.code();
                when(messageService.listHistoryForAssembly(conv)).thenReturn(List.of(
                        new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(9L, "ASSISTANT", row, 0L,
                                AiFailureNotices.mark(notice))));
                assertTrue(orchestrator.canContinue(conv), locale + " 写的标记要能续写：" + row);
                assertEquals("前半段正文。" + AgentOrchestrator.errorInterruptedTail(),
                        AiFailureNotices.withoutNotice(row, AiFailureNotices.mark(notice)), locale + " 的提示要能去掉");
                String cancel = com.checkba.service.LangText.of(AgentOrchestrator.CANCEL_MARKER_ZH, AgentOrchestrator.CANCEL_MARKER_EN);
                assertTrue(AgentOrchestrator.CANCEL_MARKERS.contains(cancel), locale + ": " + cancel);
                String recovery = AgentRunRecoveryService.interruptNotice();
                assertTrue(AgentRunRecoveryService.INTERRUPT_MARKERS.stream().anyMatch(recovery::contains), locale + ": " + recovery);
                return null;
            });
        }
    }

    @Test
    @DisplayName("审查 2317 R3-1：前端 HISTORY_INTERRUPT_TAIL 写死的繁体标记与后端转换结果一致")
    void frontendTraditionalMarkersMatchTheConverter() {
        assertTrue(AgentOrchestrator.CANCEL_MARKERS.contains("[已中斷]"), AgentOrchestrator.CANCEL_MARKERS.toString());
        assertTrue(AgentOrchestrator.INTERRUPTED_MARKERS.contains("[生成出錯，已中斷]"), AgentOrchestrator.INTERRUPTED_MARKERS.toString());
    }

    @Test
    @DisplayName("审查 2317 R3-1：繁体界面下续写失败，仍能再续写，模型读不到提示")
    void failedContinuationInTraditionalChineseCanStillBeContinued() {
        String notice = "帳戶 Credits 餘額不足";
        when(chatModelFactory.getStreamingChatModel(MODEL))
                .thenThrow(new AccountException(AccountException.Kind.CONFLICT, notice));
        com.checkba.service.AppLanguageScope.call("zh-TW", () -> {
            runContinuation("conv-continue-hant");
            return null;
        });
        String[] saved = persistedNotice("conv-continue-hant");
        assertTrue(orchestrator.canContinue(conversationIdWithRow("conv-continue-hant", saved)), saved[0]);
        String model = AiFailureNotices.forModel(saved[0], AiFailureNotices.mark(saved[1]));
        assertFalse(model.contains(notice), model);
        assertTrue(model.startsWith("前半段正文。"), model);
    }

    @Test
    @DisplayName("模型读到的正文：标记过的提示去掉、过程照留；旧版没标记的账户提示也去掉，正常回答不动（dev-board#2320）")
    void theModelNeverReadsANotice() {
        assertEquals("", AiFailureNotices.forModel("新文案，明天再改", AiFailureNotices.mark("新文案，明天再改")), "按标记认，不按措辞认");
        assertEquals("<process>x</process>", AiFailureNotices.forModel("<process>x</process>额度用完", AiFailureNotices.mark("额度用完")));
        // 审查 2317-r2 #1：没有标记前缀的助手 displayContent 是契约 D 的人话（PPT 一行失败时与 content 相同）
        assertEquals("PPTX 生成失败: x", AiFailureNotices.forModel("PPTX 生成失败: x", "PPTX 生成失败: x"));
        for (String old : List.of("账户 Credits 余额不足，充值后即可继续使用", "尚未分配 AI 额度，请到官网账户页从余额分配",
                "Your Credits balance is insufficient. Top up to continue", "Internal Error: null",
                com.checkba.util.ZhHantConverter.toTraditional("账户 Credits 余额不足，充值后即可继续使用"))) {
            assertEquals("", AiFailureNotices.forModel(old, null), old);
        }
        assertEquals("合同第二条需要修改。", AiFailureNotices.forModel("合同第二条需要修改。", null));
    }

    @Test
    @DisplayName("失败提示：每个场景都有全部 20 个语种")
    void everyNoticeHasEveryLanguage() throws Exception {
        try (var in = getClass().getResourceAsStream("/i18n/ai-failure-notices.json")) {
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(in);
            assertEquals(21, root.size());   // +balanceTooLowForRequest, platformCreditsUnavailable (0.95.2), modelNotConfigured (dev-board#2611); +emptyAnswer, emptyAnswerAfterChange (dev-board#2894); +localOnlyChat (dev-board#3009); +maintenance, maybeProcessed (dev-board#3198); +requestOutcomeUncertain (dev-board#3172)
            root.fields().forEachRemaining(e -> {
                for (com.checkba.util.AppLocale locale : com.checkba.util.AppLocale.values()) {
                    assertFalse(e.getValue().path(locale.code()).asText().isBlank(), e.getKey() + " " + locale.code());
                }
            });
        }
    }

    @Test
    @DisplayName("流开始后供应商断供、看门狗到点终止：用户看到出错状态，已出的半截正文保留，不重放（dev-board#2213）")
    void watchdogStallAfterPartialTextEndsInAVisibleErrorAndKeepsTheText() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(
                new StreamingChatLanguageModel() {
                    @Override
                    public void generate(List<ChatMessage> messages,
                                         dev.langchain4j.model.StreamingResponseHandler
                                                 <dev.langchain4j.data.message.AiMessage> handler) {
                        generate(messages, List.of(), handler);
                    }
                    @Override
                    public void generate(List<ChatMessage> messages,
                                         List<dev.langchain4j.agent.tool.ToolSpecification> tools,
                                         dev.langchain4j.model.StreamingResponseHandler
                                                 <dev.langchain4j.data.message.AiMessage> handler) {
                        calls.incrementAndGet();
                        handler.onNext("第一条：付款期限为验收后三十日");
                        if (handler instanceof ReasoningStreamingHandler rh) rh.onKeepAlive();
                        // 看门狗到点时走的就是这一条（AgentStreamHandler.armInactivityWatchdog）
                        handler.onError(new java.util.concurrent.TimeoutException("流式响应停滞超过 180 秒"));
                    }
                });

        run("conv-stall");

        String saved = lastPersistedAssistantText("conv-stall");
        assertTrue(saved.contains("第一条：付款期限为验收后三十日"), "已经流出的半截正文要留在历史里：" + saved);
        assertTrue(saved.contains("[生成出错，已中断]"), "历史里要看得出这一轮是中断的，不是写完了：" + saved);
        String payload = errorPayload();
        assertFalse(payload.isBlank(), "用户要收到一条 error 事件，界面结束转圈：" + sseEvents);
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-stall").status(),
                "运行状态要落成 ERROR，不能一直 RUNNING");
        assertEquals(1, sseEvents.stream().filter("error"::equals).count(), "只推一次 error：" + sseEvents);
        assertEquals(1, calls.get(), "半截正文已经推给用户，不能再重放一次请求");
        System.out.println("[2213] error payload: " + payload);
        System.out.println("[2213] persisted: " + saved);
    }
}
