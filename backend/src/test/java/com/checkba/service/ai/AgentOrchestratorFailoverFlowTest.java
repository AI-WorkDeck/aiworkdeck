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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 故障转移的完整链路：主模型报错 → 换备选 → 本轮继续跑完。
 *
 * <p>候选选择逻辑由 AgentOrchestratorFailoverTest 单测覆盖，这里守的是接线：
 * setOnError 真的会调工厂拿备选模型、真的会把本轮重放到底、真的给用户发了切换提示，
 * 且不可重试的 FATAL 错误不会白白多花一次调用。
 */
class AgentOrchestratorFailoverFlowTest {

    /** 主模型故意选国际档：地域拒绝那条用例要的就是「境内打国际模型」这个形态 */
    private static final String PRIMARY = "anthropic/claude-sonnet-5";
    /** 备选是区域无关（Region.GLOBAL）模型：地域拒绝时唯一能救回本轮的一类候选 */
    private static final String BACKUP = "qwen/qwen3.7-flash";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private ProjectAiMessageService messages;
    private com.checkba.repository.TokenUsageRepository usageRows;
    private ToolRegistry toolRegistry;
    private AiFailoverProperties failover;

    /** 只会报错的模型（模拟 OpenRouter 把下线模型返成 404） */
    private record FailingModel(RuntimeException error) implements StreamingChatLanguageModel {
        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            handler.onError(error);
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            handler.onError(error);
        }
    }

    /** 正常吐一段文本就收尾的模型 */
    private record HealthyModel(String text) implements StreamingChatLanguageModel {
        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            handler.onNext(text);
            handler.onComplete(Response.from(AiMessage.from(text)));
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
        messages = messageService;
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        // 交办运行（dev-board#2509）：以 assign- 开头的会话按 assignment 作用域算
        when(messageService.conversationScopeOf(org.mockito.ArgumentMatchers.startsWith("assign-")))
                .thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("整理一下这份合同"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiFailoverProperties failoverProperties = new AiFailoverProperties();
        failoverProperties.setModels(List.of(BACKUP));
        failover = failoverProperties;
        AiContextProperties contextProperties = new AiContextProperties();
        RunLoopCompactor compactor =
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties));

        runState = new AgentRunStateService(mock(com.checkba.repository.AgentRunRecordRepository.class), mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        usageRows = mock(com.checkba.repository.TokenUsageRepository.class);
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, new TokenUsageService(usageRows, chatModelFactory, mock(PlatformUsageAccountant.class)), assembler,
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
        run(conversationId, "整理一下这份合同");
    }

    private void run(String conversationId, String message) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(PRIMARY);
        orchestrator.handleUserMessage(request, 7L);
    }

    private String allText() {
        return String.join("\n", sseData);
    }

    private StreamingChatLanguageModel continuationModel(java.util.concurrent.atomic.AtomicInteger requests) {
        StreamingChatLanguageModel model = mock(StreamingChatLanguageModel.class);
        doAnswer(inv -> {
            requests.incrementAndGet();
            StreamingResponseHandler<AiMessage> handler = inv.getArgument(2);
            // An incomplete tag asks the orchestrator to make a correction round.
            handler.onComplete(Response.from(AiMessage.from("<final>")));
            return null;
        }).when(model).generate(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(), any());
        return model;
    }

    @Test
    @DisplayName("dev-board#2989: the region is lost between two rounds: the next round runs on the old default, and the user is told")
    void aRegionLostBetweenRoundsMovesTheTurnToTheOldDefault() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var first = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(first);
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("备用模型答完了"));
        when(chatModelFactory.regionReplacement(eq(PRIMARY), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(i -> requests.get() > 0 ? BACKUP : null);

        run("conv-region-lost");

        assertEquals(1, requests.get(), "no second request to the model the region no longer allows");
        assertTrue(allText().contains("备用模型答完了"), allText());
        assertTrue(allText().contains(BACKUP), "the notice names the model that goes on: " + allText());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-region-lost").status());
    }

    @Test
    @DisplayName("dev-board#2989: the region is lost after the check at the start of the round: still an open switch, never another model under the old name")
    void aRegionLostWhileTheRoundIsPreparedIsAlsoSwitchedOpenly() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var silentlyReplaced = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(silentlyReplaced);
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("备用模型答完了"));
        when(chatModelFactory.regionReplacement(eq(PRIMARY), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(null, BACKUP);

        run("conv-region-late");

        assertEquals(0, requests.get(), "nothing is sent under the old name");
        assertTrue(allText().contains("备用模型答完了"), allText());
        assertTrue(allText().contains(BACKUP), allText());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-region-late").status());
    }

    @Test
    @DisplayName("dev-board#2989: no other model reads the pictures: the turn ends with the region message and nothing is sent")
    void aRegionLostWithPicturesAndNoOtherReaderEndsTheTurn() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var model = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(any())).thenReturn(model);
        when(chatModelFactory.regionReplacement(eq(PRIMARY), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenThrow(new ChatModelFactory.RegionNotAllowedException(PRIMARY));

        run("conv-region-pictures");

        assertEquals(0, requests.get());
        assertTrue(allText().contains(LlmErrorClassifier.REGION_BLOCKED_MARKER), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-region-pictures").status());
    }

    @Test
    void continuationStopsWithRechargePayloadBeforeAnotherPaidRequest() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var model = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(model, model)
                .thenThrow(new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT, "请充值", "no_credits"));

        run("conv-credits-ended");

        assertEquals(1, requests.get(), "余额检查失败后不能再调用上一轮持有的模型");
        assertTrue(allText().contains("no_credits"), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-credits-ended").status());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
    }

    @Test
    void continuationStopsWithLoginPayloadAfterLogout() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var model = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(model, model)
                .thenThrow(com.checkba.service.account.AccountRequired.exception("platform_ai", "请登录"));

        run("conv-logged-out");

        assertEquals(1, requests.get());
        assertTrue(allText().contains("4011"), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-logged-out").status());
    }

    @Test
    void continuationUsesCurrentAccountModelInsteadOfPreviousAccountsKey() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var previousAccountModel = continuationModel(requests);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(previousAccountModel, previousAccountModel, new HealthyModel("当前账户已完成"));

        run("conv-account-switched");

        assertEquals(1, requests.get(), "账户切换后不能再调用旧账户的模型");
        assertTrue(allText().contains("当前账户已完成"), allText());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-account-switched").status());
    }

    @Test
    void domesticUncertainFailureAndEmptyResponseNeverAutomaticallyReplayPaidRequest() {
        when(chatModelFactory.isDomesticPlatform()).thenReturn(true);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new RuntimeException("status code: 502 - upstream outcome unknown")));
        run("conv-domestic-502");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-domestic-502").status());
        assertFalse(allText().contains("retrying"));
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(new HealthyModel(""));
        run("conv-domestic-empty");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-domestic-empty").status());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
    }

    @Test
    void upstreamCloudQuotaErrorRequestsRechargeWithoutFailover() {
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new RuntimeException("status code: 402 - Insufficient credits")));

        run("conv-runtime-quota");

        assertTrue(allText().contains("no_credits"), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-runtime-quota").status());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
    }

    @Test
    @DisplayName("dev-board#2509: an assignment run that hits the platform credit limit is recorded as quota; an ordinary chat records nothing")
    void assignmentRunRecordsQuotaFailureKey() {
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new RuntimeException("status code: 402 - Insufficient credits")));

        run("assign-quota");
        run("conv-plain-quota");

        assertEquals(AiFailureNotices.QUOTA_EXHAUSTED, orchestrator.takeAssignmentFailureKey("assign-quota"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-quota"), "taken once");
        assertNull(orchestrator.takeAssignmentFailureKey("conv-plain-quota"));
    }

    @Test
    @DisplayName("dev-board#2588: an assistant chat keeps why its last turn failed until the next one starts; other chats record nothing")
    void assistantChatKeepsItsLastFailureUntilTheNextTurn() {
        var policy = mock(com.checkba.service.assistant.AssistantChatPolicy.class);
        when(policy.isAssistantWorkspace(1L)).thenReturn(true);
        orchestrator.setAssistantChatPolicy(policy);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenThrow(
                com.checkba.service.account.AccountRequired.exception("platform_ai", "请登录"));
        run("conv-assistant");
        assertEquals(AgentOrchestrator.ASSIGNMENT_SIGNED_OUT, orchestrator.assistantFailureKey("conv-assistant"));

        org.mockito.Mockito.doReturn(new FailingModel(new RuntimeException("status code: 402 - Insufficient credits")))
                .when(chatModelFactory).getStreamingChatModel(PRIMARY);
        run("conv-assistant");
        assertEquals(AiFailureNotices.QUOTA_EXHAUSTED, orchestrator.assistantFailureKey("conv-assistant"));
        assertEquals(AiFailureNotices.QUOTA_EXHAUSTED, orchestrator.assistantFailureKey("conv-assistant"), "polled, so reading keeps it");
        assertNull(orchestrator.takeAssignmentFailureKey("conv-assistant"));

        org.mockito.Mockito.doReturn(new HealthyModel("好了")).when(chatModelFactory).getStreamingChatModel(PRIMARY);
        run("conv-assistant");
        assertNull(orchestrator.assistantFailureKey("conv-assistant"));

        when(policy.isAssistantWorkspace(1L)).thenReturn(false);
        org.mockito.Mockito.doReturn(new FailingModel(new RuntimeException("status code: 402 - Insufficient credits")))
                .when(chatModelFactory).getStreamingChatModel(PRIMARY);
        run("conv-matter");
        assertNull(orchestrator.assistantFailureKey("conv-matter"));
    }

    @Test
    @DisplayName("dev-board#2509: an assignment run on its own key that runs out of quota records quotaExhausted; other errors record their own key")
    void assignmentRunRecordsByokQuotaAndOtherKeys() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new RuntimeException("status code: 402 - Insufficient credits")));
        run("assign-byok-quota");
        assertEquals(AiFailureNotices.QUOTA_EXHAUSTED, orchestrator.takeAssignmentFailureKey("assign-byok-quota"));

        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new IllegalStateException("boom")));
        run("assign-other");
        String key = orchestrator.takeAssignmentFailureKey("assign-other");
        assertFalse(AiFailureNotices.isQuotaKey(key), String.valueOf(key));
    }

    @Test
    @DisplayName("走查 B2：交办会话没拿到模型就失败（没登录）→ 记下 0 次请求；发出过请求 → 至少 1 次；本进程没登记过的会话 → 不知道（null）")
    void assignmentRunsCountModelRequestsActuallySent() {
        orchestrator.noteAssignmentConversationStarted("assign-nocall");
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenThrow(com.checkba.service.account.AccountRequired.exception("platform_ai", "请登录"));
        run("assign-nocall");
        assertEquals(0, orchestrator.assignmentModelRequestsSent("assign-nocall"));

        org.mockito.Mockito.doReturn(new FailingModel(new IllegalStateException("boom")))
                .when(chatModelFactory).getStreamingChatModel(PRIMARY);
        orchestrator.noteAssignmentConversationStarted("assign-called");
        run("assign-called");
        assertTrue(orchestrator.assignmentModelRequestsSent("assign-called") >= 1);

        assertNull(orchestrator.assignmentModelRequestsSent("assign-restarted"), "not seen by this process: unknown");
        orchestrator.forgetAssignmentConversation("assign-called");
        assertNull(orchestrator.assignmentModelRequestsSent("assign-called"));
    }

    @Test
    @DisplayName("走查 B1：交办会话记下最后一轮的回答（只这一轮），取一次即清；普通对话不记")
    void assignmentRunsKeepTheFinalRoundAnswer() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(new HealthyModel("# 摘要\n交付的正文"));
        run("assign-final");
        run("conv-plain-final");
        String last = orchestrator.takeAssignmentFinalAnswer("assign-final");
        assertNotNull(last);
        assertTrue(last.contains("交付的正文"), last);
        assertNull(orchestrator.takeAssignmentFinalAnswer("assign-final"), "taken once");
        assertNull(orchestrator.takeAssignmentFinalAnswer("conv-plain-final"));
    }

    private static String affordBody(int affordable, String limitSource) {
        return "{\"error\":{\"message\":\"This request requires more credits, or fewer max_tokens. You requested up to 32768 tokens, but can only afford "
                + affordable + ". To increase, visit https://openrouter.ai/settings/credits\",\"code\":402,\"metadata\":{\"limit_source\":\""
                + limitSource + "\"}}}";
    }

    @Test
    @DisplayName("0.95.1 winpc: intl platform 402 from OpenRouter's own account credits is not the user's wallet: no top-up, no 'ran out'")
    void intlPlatformAccountCreditsRefusalIsNotReportedAsTheUsersWallet() {
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.intlPlatform()).thenReturn(true);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(402, affordBody(1500, "openrouter_credits"))));

        run("conv-intl-platform-credits");

        assertTrue(allText().contains("[AI_NOTICE:platformCreditsUnavailable]"), allText());
        assertFalse(allText().contains("no_credits"), allText());
        assertFalse(allText().contains("AI_QUOTA_EXHAUSTED"), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-intl-platform-credits").status());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
    }

    @Test
    @DisplayName("0.95.1 winpc: wallet has money but not enough for this request: top-up notice says 'too low for this request', not 'ran out'")
    void walletTooLowForThisRequestSaysSo() {
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.intlPlatform()).thenReturn(true);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(
                new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(402, affordBody(1500, "openrouter_key_limit"))));

        run("conv-intl-key-limit");

        assertTrue(allText().contains("no_credits"), allText());
        assertTrue(allText().contains("\"notice\":\"balanceTooLowForRequest\""), allText());
        assertFalse(allText().contains("已用完") || allText().contains("run out"), allText());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
    }

    @Test
    @DisplayName("模型下线 404：立刻换备选把本轮跑完，用户看到切换提示而不是报错")
    void switchesToBackupOnModelOffline() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException(
                        "status code: 404 - No endpoints found for " + PRIMARY)));
        when(chatModelFactory.getStreamingChatModel(BACKUP))
                .thenReturn(new HealthyModel("好的，我先读一下合同。"));

        run("conv-failover");

        verify(chatModelFactory, org.mockito.Mockito.times(2)).getStreamingChatModel(BACKUP);
        assertTrue(allText().contains("已自动切换到备用模型"), "必须明确告诉用户换了模型：" + allText());
        assertTrue(allText().contains(BACKUP), "提示里要点名切到了哪个模型");
        assertFalse(sseEvents.contains("error"), "换成功就不该再给用户报错");
        assertTrue(sseEvents.contains("bubble_end"), "本轮应正常收尾");
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-failover").status());
    }

    @Test
    @DisplayName("SDK 同步抛错也走模型切换，旧回调不得再次修改已完成的轮次")
    void synchronousFailureUsesSameTerminalGateAndFailover() {
        var captured = new java.util.concurrent.atomic.AtomicReference<StreamingResponseHandler<AiMessage>>();
        StreamingChatLanguageModel primary = new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                captured.set(handler);
                throw new RuntimeException("status code: 404 - No endpoints found");
            }
            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        };
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(primary);
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("已完成"));

        run("conv-sync-failure");

        verify(chatModelFactory, org.mockito.Mockito.times(2)).getStreamingChatModel(BACKUP);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-sync-failure").status());
        int eventCount = sseEvents.size();
        captured.get().onNext("迟到的内容");
        captured.get().onError(new RuntimeException("late error"));
        assertEquals(eventCount, sseEvents.size(), "同步失败后必须关闭原 handler 与看门狗");
        assertFalse(sseEvents.contains("error"));
    }

    @Test
    @DisplayName("地域 403：换到区域无关模型把本轮跑完，提示里点名原因与新模型")
    void switchesToRegionAgnosticModelOnRegionBlock() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException(
                        "status code: 403 - This model is not available in your region")));
        when(chatModelFactory.getStreamingChatModel(BACKUP))
                .thenReturn(new HealthyModel("好的，我先读一下合同。"));

        run("conv-region");

        verify(chatModelFactory, org.mockito.Mockito.times(2)).getStreamingChatModel(BACKUP);
        assertTrue(allText().contains("在当前网络环境不可用"), "要说清原模型为什么不能用：" + allText());
        assertTrue(allText().contains(BACKUP), "要点名切到了哪个模型");
        assertFalse(sseEvents.contains("error"), "换成功就不该再给用户报错");
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-region").status());
    }

    @Test
    @DisplayName("地域 403 且备选链里全是国际档：终态报错带 AI_REGION_BLOCKED 标记供前端换文案")
    void tagsTerminalErrorWhenNoRegionAgnosticBackupExists() {
        AiFailoverProperties internationalOnly = new AiFailoverProperties();
        internationalOnly.setModels(List.of("google/gemini-3.6-flash"));
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException(
                        "status code: 403 - This model is not available in your region")));

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-region-dead-end");
        request.setMessage("整理一下这份合同");
        request.setModel(PRIMARY);
        orchestratorWith(internationalOnly).handleUserMessage(request, 7L);

        verify(chatModelFactory, never()).getStreamingChatModel(eq("google/gemini-3.6-flash"));
        assertTrue(sseEvents.contains("error"), "无可用备选时应终态报错");
        assertTrue(allText().contains(LlmErrorClassifier.REGION_BLOCKED_MARKER),
                "错误载荷必须带标记，否则前端只能显示上游英文原文：" + allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR,
                runState.get("conv-region-dead-end").status());
    }

    @Test
    @DisplayName("断网（UnknownHost）：只重试 1 次、不换模型，终态载荷带 AI_NETWORK_UNREACHABLE（dev-board#602）")
    void networkUnreachableRetriesOnceThenTerminatesWithMarker() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException("Error while streaming response",
                        new java.net.UnknownHostException("openrouter.ai"))));
        when(chatModelFactory.getStreamingChatModel(BACKUP))
                .thenReturn(new HealthyModel("不应该被用到"));

        run("conv-offline");

        // 重试是排在 LLM_RETRY_SCHEDULER 上的（2s），等它跑完这一轮
        long deadline = System.currentTimeMillis() + 15000;
        while (!sseEvents.contains("error") && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }

        assertTrue(sseEvents.contains("error"), "断网必须在一次重试后就给出终态，不能挂着：" + allText());
        assertTrue(allText().contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER),
                "终态载荷要带标记，前端才能说「网络连接异常」而不是甩一个主机名：" + allText());
        verify(chatModelFactory, never()).getStreamingChatModel(eq(BACKUP));
        assertTrue(allText().contains("第 1/1 次"),
                "退避提示要如实说只重试一次：" + allText());
        assertTrue(allText().contains("连不上"),
                "退避提示要说是连不上，而不是「模型服务暂时不可用」：" + allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-offline").status());
    }

    /**
     * 先流出一段思考、再以超时收场的模型（dev-board#1061：Kimi K3 一轮纯思考撞上 callTimeout）。
     * 计数用来断言「同一个模型没有被原样重放」。
     */
    private static final class ThinkThenTimeoutModel implements StreamingChatLanguageModel {
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final boolean think;
        ThinkThenTimeoutModel(boolean think) { this.think = think; }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            calls.incrementAndGet();
            if (think) ((ReasoningStreamingHandler) handler).onReasoning("先看看这个文件是什么……");
            handler.onError(new java.io.IOException("timeout"));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }
    }

    @Test
    @DisplayName("已流出思考的轮超时：不同模型原样重放，直接换备选（dev-board#1061）")
    void reasoningOnlyTimeoutSkipsSameModelRetryAndFailsOver() {
        ThinkThenTimeoutModel primary = new ThinkThenTimeoutModel(true);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(primary);
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("这是一份保密协议。"));

        run("conv-think-timeout");

        verify(chatModelFactory, org.mockito.Mockito.times(2)).getStreamingChatModel(BACKUP);
        assertEquals(1, primary.calls.get(), "思考过的轮不许同模型重放——每重放一次都是从头想、从头计费");
        assertFalse(allText().contains("秒后自动重试"), "不该出现同模型退避提示：" + allText());
        assertTrue(allText().contains("已自动切换到备用模型"), "要告诉用户换了模型：" + allText());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-think-timeout").status());
    }

    @Test
    @DisplayName("已流出思考的轮超时且无备选：直接终态报错，不退避重放")
    void reasoningOnlyTimeoutWithoutBackupTerminates() {
        ThinkThenTimeoutModel primary = new ThinkThenTimeoutModel(true);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(primary);
        AiFailoverProperties empty = new AiFailoverProperties();
        empty.setModels(List.of());
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-think-timeout-nochain");
        request.setMessage("这是什么文件？");
        request.setModel(PRIMARY);
        orchestratorWith(empty).handleUserMessage(request, 7L);

        assertEquals(1, primary.calls.get());
        assertFalse(allText().contains("秒后自动重试"), allText());
        assertTrue(sseEvents.contains("error"));
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-think-timeout-nochain").status());
    }

    @Test
    @DisplayName("零字节（既无正文也无思考）超时：仍按原样退避重放同模型")
    void silentTimeoutStillRetriesSameModel() {
        ThinkThenTimeoutModel primary = new ThinkThenTimeoutModel(false);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(primary);
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("不应该被用到"));

        run("conv-silent-timeout");

        assertTrue(allText().contains("秒后自动重试"), "零字节超时仍走同模型退避：" + allText());
        verify(chatModelFactory, never()).getStreamingChatModel(eq(BACKUP));
    }

    private static final String TOS_BODY = "{\"error\":{\"message\":\"This request violates the provider Terms Of Service.\",\"code\":403,\"metadata\":{\"reason\":\"violation of provider Terms Of Service\"}}}";

    @Test
    @DisplayName("国际站开放权重模型：国际站平台遇到 ToS 403 不报错，改用备用模型 Kimi K3 重试一次")
    void intlTermsOfServiceRefusalRetriesOnceWithTheBackup() {
        String backup = KIMI;
        intlPlatform(DEEPSEEK, KIMI);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(403, TOS_BODY)));
        when(chatModelFactory.getStreamingChatModel(backup)).thenReturn(new HealthyModel("已改用备用模型"));

        run("conv-intl-tos");

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel(eq(backup));
        assertTrue(allText().contains("Kimi K3"), allText());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-intl-tos").status());
    }

    @Test
    @DisplayName("国际站开放权重模型：安全网只重试一次——备用模型也被 ToS 拒绝时终态报错，不打转")
    void intlTermsOfServiceSafetyNetFiresOnlyOnce() {
        String backup = KIMI;
        intlPlatform(DEEPSEEK, KIMI);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(403, TOS_BODY)));
        java.util.concurrent.atomic.AtomicInteger backupCalls = new java.util.concurrent.atomic.AtomicInteger();
        StreamingChatLanguageModel refusedBackup = new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                backupCalls.incrementAndGet();
                handler.onError(new dev.ai4j.openai4j.OpenAiHttpException(403, TOS_BODY));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        };
        when(chatModelFactory.getStreamingChatModel(backup)).thenReturn(refusedBackup);

        run("conv-intl-tos-twice");

        assertEquals(1, backupCalls.get(), "the safety net retries once, then gives up");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-intl-tos-twice").status());
    }

    @Test
    @DisplayName("国际站开放权重模型：非国际站平台（国内/自备 Key）ToS 403 行为不变：FATAL 终态、不换模型")
    void termsOfServiceRefusalOutsideIntlPlatformStaysFatal() {
        when(chatModelFactory.intlPlatform()).thenReturn(false);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(403, TOS_BODY)));

        run("conv-byok-tos");

        verify(chatModelFactory, never()).getStreamingChatModel(eq(BACKUP));
        verify(chatModelFactory, never()).intlDefaultModel();
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-byok-tos").status());
    }

    @Test
    @DisplayName("鉴权类 FATAL 错误不换模型：重放也不会好，白换一次还多花一次调用")
    void doesNotFailoverOnFatalError() {
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException("status code: 401 - no auth credentials found")));

        run("conv-fatal");

        verify(chatModelFactory, never()).getStreamingChatModel(eq(BACKUP));
        assertTrue(sseEvents.contains("error"), "应终局报错让用户去查 key");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-fatal").status());
    }

    @Test
    @DisplayName("备选链为空：干净地终态报错，不空转也不乱切")
    void terminatesWhenChainIsEmpty() {
        // 用 404（不重试）避免 5xx 的退避把测试拖成分钟级
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException("status code: 404 - No endpoints found")));
        when(chatModelFactory.getStreamingChatModel(BACKUP))
                .thenReturn(new HealthyModel("不应该被用到"));

        AiFailoverProperties empty = new AiFailoverProperties();
        empty.setModels(List.of());
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-empty-chain");
        request.setMessage("整理一下这份合同");
        request.setModel(PRIMARY);
        orchestratorWith(empty).handleUserMessage(request, 7L);

        verify(chatModelFactory, never()).getStreamingChatModel(eq(BACKUP));
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-empty-chain").status());
    }

    /** 用另一份故障转移配置重建编排器（其余依赖复用 setUp 里的桩） */
    private AgentOrchestrator orchestratorWith(AiFailoverProperties failoverProperties) {
        AiContextProperties contextProperties = new AiContextProperties();
        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(UserMessage.from("整理一下这份合同"))));
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        return new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), failoverProperties,
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    // ---- 零留存（#2274）：起跑模型强制零留存或遇到零留存拒绝后，本轮每一跳都只许落在零留存模型上 ----
    private static final String ZDR_BACKUP = "deepseek/deepseek-v4-flash";
    private static final String DATA_POLICY_404 =
            "{\"error\":{\"code\":404,\"message\":\"No endpoints found matching your data policy (Zero data retention)\"}}";

    private void zdrList(String... ids) {
        java.util.Set<String> zdr = new java.util.HashSet<>();
        for (String id : ids) zdr.add(id.toLowerCase(java.util.Locale.ROOT));
        when(chatModelFactory.isZdrForced(any())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            return id != null && zdr.contains(id.trim().toLowerCase(java.util.Locale.ROOT));
        });
    }

    private void runWith(AiFailoverProperties chain, String conversationId) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("整理一下这份合同");
        request.setModel(PRIMARY);
        orchestratorWith(chain).handleUserMessage(request, 7L);
    }

    private static AiFailoverProperties chain(String... models) {
        AiFailoverProperties p = new AiFailoverProperties();
        p.setModels(List.of(models));
        return p;
    }

    @Test
    @DisplayName("零留存拒绝（HTTP 404 data policy）：跳过链里排前面的非零留存模型，换到零留存模型跑完本轮")
    void dataPolicyRefusalSkipsNonZdrCandidates() {
        zdrList(PRIMARY, ZDR_BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(404, DATA_POLICY_404)));
        when(chatModelFactory.getStreamingChatModel(ZDR_BACKUP)).thenReturn(new HealthyModel("好的。"));

        runWith(chain(BACKUP, ZDR_BACKUP), "conv-zdr-1");

        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel(ZDR_BACKUP);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-zdr-1").status());
    }

    @Test
    @DisplayName("两跳（复审 B1）：零留存拒绝 → 零留存备选又失败 → 终态，绝不落到非零留存模型")
    void secondHopAfterDataPolicyRefusalNeverLeavesZdr() {
        zdrList(PRIMARY, ZDR_BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(404, DATA_POLICY_404)));
        when(chatModelFactory.getStreamingChatModel(ZDR_BACKUP))
                .thenReturn(new FailingModel(new RuntimeException("status code: 404 - No endpoints found for " + ZDR_BACKUP)));
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("不该到这里"));

        runWith(chain(ZDR_BACKUP, BACKUP), "conv-zdr-2");

        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        assertTrue(sseEvents.contains("error"), "零留存候选用完 -> 终态");
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-zdr-2").status());
    }

    @Test
    @DisplayName("起跑模型强制零留存：普通 404 也只换到零留存模型（lead 定的强规则）")
    void zdrOriginKeepsEveryHopInsideZdrWhateverTheError() {
        zdrList(PRIMARY, ZDR_BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException("status code: 404 - No endpoints found for " + PRIMARY)));
        when(chatModelFactory.getStreamingChatModel(ZDR_BACKUP)).thenReturn(new HealthyModel("好的。"));

        runWith(chain(BACKUP, ZDR_BACKUP), "conv-zdr-3");

        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-zdr-3").status());
    }

    @Test
    @DisplayName("零留存拒绝且链里没有零留存模型：终态带 AI_DATA_POLICY_UNAVAILABLE 标记")
    void dataPolicyRefusalWithoutZdrBackupTagsTerminal() {
        zdrList(PRIMARY);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(404, DATA_POLICY_404)));

        runWith(chain(BACKUP), "conv-zdr-4");

        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        assertTrue(allText().contains(LlmErrorClassifier.DATA_POLICY_UNAVAILABLE_MARKER), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-zdr-4").status());
    }

    @Test
    @DisplayName("起跑模型不在零留存名单：普通 404 照旧按链换（qwen 可用）")
    void nonZdrOriginKeepsTodaysChain() {
        zdrList(ZDR_BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new RuntimeException("status code: 404 - No endpoints found for " + PRIMARY)));
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("好的。"));

        runWith(chain(BACKUP, ZDR_BACKUP), "conv-zdr-5");

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel(BACKUP);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-zdr-5").status());
    }

    @Test
    @DisplayName("复审 B1'：起跑模型不在名单 → 零留存拒绝 → 零留存备选又失败 → 终态，拒绝对本轮是粘性的，绝不落到 qwen")
    void dataPolicyRefusalIsStickyForTheRunEvenFromAnUnlistedStart() {
        zdrList(ZDR_BACKUP);
        when(chatModelFactory.getStreamingChatModel(PRIMARY))
                .thenReturn(new FailingModel(new dev.ai4j.openai4j.OpenAiHttpException(404, DATA_POLICY_404)));
        when(chatModelFactory.getStreamingChatModel(ZDR_BACKUP))
                .thenReturn(new FailingModel(new RuntimeException("status code: 404 - No endpoints found for " + ZDR_BACKUP)));
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(new HealthyModel("不该到这里"));

        runWith(chain(ZDR_BACKUP, BACKUP), "conv-zdr-6");

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel(ZDR_BACKUP);
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-zdr-6").status());
    }

    // ---- 国际站：备用模型是 Kimi K3，Kimi K3 自己失败时换 DeepSeek V4 Pro ----
    private static final String DEEPSEEK = "deepseek/deepseek-v4-pro";
    private static final String KIMI = "moonshotai/kimi-k3";
    private static final String GROK = "x-ai/grok-4.3";
    private static final java.util.Map<String, String> NAMES =
            java.util.Map.of(DEEPSEEK, "DeepSeek V4 Pro", KIMI, "Kimi K3", GROK, "Grok 4.3");

    /** 国际站平台通道，换哪个模型由真的目录决定。 */
    private void intlPlatform(String... offered) {
        String body = "{\"data\":[" + java.util.Arrays.stream(offered).map(id -> "{\"id\":\"" + id + "\",\"name\":\"" + NAMES.get(id)
                + "\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},\"supported_parameters\":[\"tools\"],"
                + "\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.00001\"}}")
                .collect(java.util.stream.Collectors.joining(",")) + "]}";
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null));
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel,
                (method, url, key, b) -> new com.checkba.service.account.AccountTransport.Reply(200, body), "https://openrouter.ai/api/v1");
        when(chatModelFactory.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.intlPlatform()).thenReturn(true);
        when(chatModelFactory.usesProviderCatalog()).thenReturn(true);
        when(chatModelFactory.isZdrForced(any())).thenReturn(true);
        when(chatModelFactory.effectiveModelSupportsTools(any())).thenReturn(true);
        when(chatModelFactory.intlDefaultModel()).thenReturn(DEEPSEEK);
        when(chatModelFactory.knownModelName(any())).thenAnswer(inv -> NAMES.get(inv.<String>getArgument(0)));
        when(chatModelFactory.adaptPlatformRoute(any(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(inv -> {
            SmartModelRouter.RouteDecision route = inv.getArgument(0);
            return route.routed() ? catalog.adapt(route, inv.getArgument(1)) : route;
        });
        when(chatModelFactory.platformFailover(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(inv ->
                catalog.failover(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));
    }

    /** 下线（不重试，直接换模型），并数发出过几次请求。 */
    private java.util.concurrent.atomic.AtomicInteger offline(String id) {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        when(chatModelFactory.getStreamingChatModel(id)).thenReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                requests.incrementAndGet();
                handler.onError(new RuntimeException("status code: 404 - No endpoints found for " + id));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        });
        return requests;
    }

    private void runModel(String model, String conversationId) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("整理一下这份合同");
        request.setModel(model);
        orchestrator.handleUserMessage(request, 7L);
    }

    private String lastBubbleEnd() {
        return sseData.get(sseEvents.lastIndexOf("bubble_end"));
    }

    @Test
    @DisplayName("国际站选了 DeepSeek V4 Pro 而它失败：Kimi K3 接手；提示、结束事件与落库的回答都写真正回答的模型名")
    void intlChosenDeepSeekFailsKimiAnswersAndIsNamed() {
        intlPlatform(DEEPSEEK, KIMI, GROK);
        offline(DEEPSEEK);
        when(chatModelFactory.getStreamingChatModel(KIMI)).thenReturn(new HealthyModel("好的。"));

        runModel(DEEPSEEK, "conv-intl-ds");

        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-intl-ds").status());
        verify(chatModelFactory, never()).getStreamingChatModel(GROK);
        assertTrue(allText().contains("模型「DeepSeek V4 Pro」") && allText().contains("备用模型「Kimi K3」"), allText());
        assertEquals("Kimi K3", cn.hutool.json.JSONUtil.parseObj(lastBubbleEnd()).getStr("answeredModel"));
        verify(messages, org.mockito.Mockito.atLeastOnce()).upsertAssistantMessage(any(), any(), eq("conv-intl-ds"), any(),
                org.mockito.ArgumentMatchers.contains("好的。"), any(), any(), any(), eq("Kimi K3"));
    }

    @Test
    @DisplayName("国际站选了 Kimi K3 而它失败：换 DeepSeek V4 Pro")
    void intlChosenKimiFailsDeepSeekAnswers() {
        intlPlatform(GROK, DEEPSEEK, KIMI);
        var kimi = offline(KIMI);
        when(chatModelFactory.getStreamingChatModel(DEEPSEEK)).thenReturn(new HealthyModel("好的。"));

        runModel(KIMI, "conv-intl-kimi");

        assertEquals(1, kimi.get());
        verify(chatModelFactory, never()).getStreamingChatModel(GROK);
        assertEquals("DeepSeek V4 Pro", cn.hutool.json.JSONUtil.parseObj(lastBubbleEnd()).getStr("answeredModel"));
    }

    @Test
    @DisplayName("国际站选了别的模型：先 Kimi K3、再 DeepSeek V4 Pro，都失败就照常报错；每个模型只请求一次")
    void intlBothBackupsTriedEndsWithTheNormalError() {
        intlPlatform(DEEPSEEK, KIMI, GROK);
        var grok = offline(GROK);
        var kimi = offline(KIMI);
        var deepSeek = offline(DEEPSEEK);

        runModel(GROK, "conv-intl-none-left");

        assertEquals(List.of(1, 1, 1), List.of(grok.get(), kimi.get(), deepSeek.get()));
        assertTrue(allText().indexOf("备用模型「Kimi K3」") < allText().indexOf("备用模型「DeepSeek V4 Pro」"), allText());
        assertTrue(allText().contains("备用模型「Kimi K3」"), allText());
        assertTrue(sseEvents.contains("error"));
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-intl-none-left").status());
    }

    @Test
    @DisplayName("国际站智能模式换了模型：按钮上的模型名跟着换（再发一次 model_routed）")
    void intlAutoSaysWhichModelTookOver() {
        intlPlatform(DEEPSEEK, KIMI);
        offline(DEEPSEEK);
        when(chatModelFactory.getStreamingChatModel(KIMI)).thenReturn(new HealthyModel("好的。"));

        runModel("auto", "conv-intl-auto");

        var routed = cn.hutool.json.JSONUtil.parseObj(sseData.get(sseEvents.lastIndexOf("model_routed")));
        assertEquals(KIMI, routed.getStr("effectiveModel"));
        assertEquals("Kimi K3", routed.getStr("effectiveModelName"));
    }

    @Test
    @DisplayName("备用模型写了前半段、断开后接着写：结束事件仍写原来的模型名，与重开后看到的一致")
    void aContinuedAnswerKeepsTheNameOfTheBackupThatWroteIt() {
        intlPlatform(DEEPSEEK, KIMI);
        when(chatModelFactory.getStreamingChatModel(DEEPSEEK)).thenReturn(new HealthyModel("后半段。"));
        when(messages.listHistoryForAssembly("conv-intl-continue")).thenReturn(List.of(
                new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(9L, "ASSISTANT",
                        "前半段。" + AgentOrchestrator.errorInterruptedTail(), 0L)));
        when(messages.answeredModelOf(9L)).thenReturn("Kimi K3");

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-intl-continue");
        request.setMessage("continue");
        request.setModel(DEEPSEEK);
        request.setContinueTurn(true);
        orchestrator.handleUserMessage(request, 7L);

        assertEquals("Kimi K3", cn.hutool.json.JSONUtil.parseObj(lastBubbleEnd()).getStr("answeredModel"));
        verify(messages, org.mockito.Mockito.atLeastOnce()).upsertAssistantMessage(any(), any(), eq("conv-intl-continue"), eq(9L),
                org.mockito.ArgumentMatchers.contains("后半段。"), any(), any(), any(), eq("Kimi K3"));
    }

    @Test
    @DisplayName("没有换过模型：结束事件不带 answeredModel")
    void anAnswerWithoutASwitchNamesNoModel() {
        intlPlatform(DEEPSEEK, KIMI);
        when(chatModelFactory.getStreamingChatModel(DEEPSEEK)).thenReturn(new HealthyModel("好的。"));
        runModel(DEEPSEEK, "conv-intl-plain");
        assertFalse(lastBubbleEnd().contains("answeredModel"), lastBubbleEnd());
    }

    @Test
    @DisplayName("一轮里先后用了两个模型：用量各记各的模型，费用各按各的单价")
    void aTurnWithBothModelsIsRecordedAndPricedPerModel() {
        intlPlatform(DEEPSEEK, KIMI);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(chatModelFactory.getStreamingChatModel(DEEPSEEK)).thenReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                // 第一步完成（未闭合的标签让编排器再走一步），第二步失败
                if (calls.incrementAndGet() == 1) handler.onComplete(Response.from(AiMessage.from("<final>"),
                        new dev.langchain4j.model.output.TokenUsage(1013, 107)));
                else handler.onError(new RuntimeException("status code: 404 - No endpoints found for " + DEEPSEEK));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        });
        when(chatModelFactory.getStreamingChatModel(KIMI)).thenReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                handler.onNext("好的。");
                handler.onComplete(Response.from(AiMessage.from("好的。"), new dev.langchain4j.model.output.TokenUsage(2017, 53)));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        });

        runModel(DEEPSEEK, "conv-intl-both");

        var saved = org.mockito.ArgumentCaptor.forClass(com.checkba.model.entity.TokenUsage.class);
        verify(usageRows, org.mockito.Mockito.times(2)).save(saved.capture());
        assertEquals(List.of(DEEPSEEK, KIMI), saved.getAllValues().stream().map(u -> u.getModel()).toList());
        assertEquals(List.of(1120, 2070), saved.getAllValues().stream().map(u -> u.getTotalTokens()).toList());

        ModelPriceDisplayService prices = mock(ModelPriceDisplayService.class);
        when(prices.currentRate()).thenReturn(new ModelPriceDisplayService.ChargedRate("USD", 1, 1.2, "reported", "default", null));
        PlatformModelCatalog list = mock(PlatformModelCatalog.class);
        when(list.international()).thenReturn(true);
        RecentUsageService recent = new RecentUsageService(mock(com.checkba.repository.PlatformTurnChargeRepository.class),
                mock(TurnCostService.class), prices, list, mock(com.checkba.service.account.AccountService.class));
        try {
            java.util.Map<String, Long> charged = new java.util.HashMap<>();
            // 没有轮次标记（测试里没有安装标识）：每次调用一行
            for (var line : recent.lines(7L, saved.getAllValues(), 50, java.time.Duration.ofSeconds(5))) charged.put(line.model(), line.micros());
            // (1013 × 1.91 + 107 × 3.83) × 1.2 与 (2017 × 3.3 + 53 × 16.5) × 1.2，向上取整
            assertEquals(java.util.Map.of(DEEPSEEK, 2814L, KIMI, 9037L), charged);
        } finally {
            recent.shutdown();
        }
    }

    // ---- 没有给出回答（dev-board#2894）：换一次模型，已改动过东西时不换 ----

    private static final String EMPTY_ANSWER_TEXT =
            "> 模型这次没有给出回答。请再发一次，或换一个模型。已完成的步骤照常计入用量。";
    private static final String EMPTY_AFTER_CHANGE_TEXT =
            "> 模型可能已经改动了部分内容，但没有给出说明。请先查看文件和日程，再决定是否重新发送。已完成的步骤照常计入用量。";
    private static final String THIRD = "minimax/minimax-m3";

    /** 一次请求做什么。 */
    private interface Step extends java.util.function.Consumer<StreamingResponseHandler<AiMessage>> { }

    /** 流正常收尾却没有给出回答：真实传输层走 onError(EmptyResponseException)，用量带在异常上。 */
    private static Step empty(int in, int out, String... streamed) {
        return h -> {
            for (String s : streamed) h.onNext(s);
            h.onError(new OpenRouterStreamingChatModel.EmptyResponseException(new dev.langchain4j.model.output.TokenUsage(in, out)));
        };
    }

    private static Step reasoningThen(Step step) {
        return h -> {
            ((ReasoningStreamingHandler) h).onReasoning("先核对第三条……");
            step.accept(h);
        };
    }

    private static Step fails(String message) {
        return h -> h.onError(new RuntimeException(message));
    }

    private static Step answers(String text) {
        return h -> {
            h.onNext(text);
            h.onComplete(Response.from(AiMessage.from(text), new dev.langchain4j.model.output.TokenUsage(2017, 53)));
        };
    }

    private static Step callsTool(String name) {
        return h -> h.onComplete(Response.from(AiMessage.from(List.of(dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                .id("t1").name(name).arguments("{}").build()))));
    }

    /** 用户自己要求记日程：task_create 直接执行，不先出确认卡（dev-board#2895）。 */
    private static final String SCHEDULE_REQUEST = "整理一下这份合同，把 10 月 8 日开庭记进日程";

    /** 给这个模型排好每次请求做什么（用完即失败），返回请求次数。 */
    private java.util.concurrent.atomic.AtomicInteger script(String id, Step... steps) {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                int i = requests.getAndIncrement();
                if (i >= steps.length) throw new AssertionError("unexpected request " + (i + 1) + " to " + id);
                steps[i].accept(handler);
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                 StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        }).when(chatModelFactory).getStreamingChatModel(id);
        return requests;
    }

    private void tool(String name, boolean readOnly, boolean success) {
        when(toolRegistry.isReadOnlyTool(name)).thenReturn(readOnly);
        when(toolRegistry.execute(eq(name), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, success));
    }

    private String errorEvent() {
        return sseData.get(sseEvents.lastIndexOf("error"));
    }

    /** 最后一次落库的回答（对话重开时看到的）。 */
    private String savedAnswer() {
        return org.mockito.Mockito.mockingDetails(messages).getInvocations().stream()
                .filter(inv -> inv.getMethod().getName().equals("upsertAssistantMessage"))
                .map(inv -> (String) inv.getArgument(4)).reduce((x, y) -> y).orElseThrow();
    }

    private void endsWith(String conversationId, String key, String text) {
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get(conversationId).status());
        assertTrue(errorEvent().contains("AI_EMPTY_ANSWER"), errorEvent());
        assertTrue(errorEvent().endsWith("[AI_NOTICE:" + key + "]"), errorEvent());
        assertTrue(savedAnswer().endsWith(text), savedAnswer());
    }

    @Test
    @DisplayName("#2894：没有给出回答 → 换备用模型回答；两个模型的用量各记一次")
    void emptyAnswerIsAnsweredByTheBackupAndBothAreRecorded() {
        var primary = script(PRIMARY, empty(1013, 107));
        var backup = script(BACKUP, answers("第三条的违约金过高。"));

        run("conv-empty");

        assertEquals(List.of(1, 1), List.of(primary.get(), backup.get()));
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty").status());
        assertTrue(savedAnswer().contains("第三条的违约金过高。"), savedAnswer());
        assertTrue(allText().contains("没有给出回答"), "说明为什么换模型：" + allText());
        var saved = org.mockito.ArgumentCaptor.forClass(com.checkba.model.entity.TokenUsage.class);
        verify(usageRows, org.mockito.Mockito.times(2)).save(saved.capture());
        assertEquals(List.of(PRIMARY, BACKUP), saved.getAllValues().stream().map(u -> u.getModel()).toList());
        assertEquals(List.of(1120, 2070), saved.getAllValues().stream().map(u -> u.getTotalTokens()).toList());
    }

    @Test
    @DisplayName("#2894：只想了没回答，照样换模型")
    void reasoningWithoutAnswerSwitches() {
        script(PRIMARY, reasoningThen(empty(10, 2)));
        var backup = script(BACKUP, answers("好的。"));
        run("conv-empty-reasoning");
        assertEquals(1, backup.get());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-reasoning").status());
    }

    @Test
    @DisplayName("#2894：只流出空白，照样换模型；已流出正文则不换")
    void whitespaceSwitchesButVisibleTextDoesNot() {
        script(PRIMARY, empty(10, 2, "\n\n", "  "));
        var backup = script(BACKUP, answers("好的。"), answers("不该再问"));
        run("conv-empty-blank");
        assertEquals(1, backup.get());
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-blank").status());

        script(PRIMARY, empty(10, 2, "第三条"));
        run("conv-empty-half");
        assertEquals(1, backup.get(), "用户已经看到正文，不再换模型");
        assertTrue(savedAnswer().contains("第三条"), savedAnswer());
        assertFalse(errorEvent().contains("AI_EMPTY_ANSWER"), "已有正文，不说没有给出回答：" + errorEvent());
    }

    @Test
    @DisplayName("#2894：备用模型也没有给出回答 → 一共两次请求，不换第三个")
    void bothEmptyEndsAfterTwoRequests() {
        failover.setModels(List.of(BACKUP, THIRD));
        var primary = script(PRIMARY, empty(10, 2));
        var backup = script(BACKUP, empty(20, 4));
        var third = script(THIRD, answers("不该问到"));

        run("conv-empty-both");

        assertEquals(List.of(1, 1, 0), List.of(primary.get(), backup.get(), third.get()));
        endsWith("conv-empty-both", "emptyAnswer", EMPTY_ANSWER_TEXT);
        assertFalse(savedAnswer().contains(EMPTY_AFTER_CHANGE_TEXT));
        verify(usageRows, org.mockito.Mockito.times(2)).save(any());
    }

    @Test
    @DisplayName("#2894：换过一次之后，备用模型不论出什么错都不再换第三个")
    void noThirdModelWhateverTheBackupFailsWith() {
        failover.setModels(List.of(BACKUP, THIRD));
        for (Step failure : List.of(fails("status code: 404 - No endpoints found for " + BACKUP),
                // 已经在思考：不在同一模型上重试，原本会直接换模型
                reasoningThen(fails("status code: 502 - upstream")))) {
            script(PRIMARY, empty(10, 2));
            var backup = script(BACKUP, failure);
            var third = script(THIRD, answers("不该问到"));
            run("conv-empty-then-error");
            assertEquals(List.of(1, 0), List.of(backup.get(), third.get()));
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-empty-then-error").status());
            assertFalse(errorEvent().contains("AI_EMPTY_ANSWER"), "说的是备用模型的错：" + errorEvent());
        }
    }

    @Test
    @DisplayName("#2894：国际站服务条款拒绝的那张安全网，换过一次之后也不再换")
    void noThirdModelThroughTheProviderTermsNet() {
        intlPlatform(DEEPSEEK, KIMI, GROK);
        var tos = fails("status code: 403 - The request is prohibited due to a violation of provider Terms Of Service.");
        var first = script(DEEPSEEK, empty(10, 2));
        var others = List.of(script(KIMI, tos, tos), script(GROK, tos, tos));
        runModel(DEEPSEEK, "conv-empty-tos");
        assertEquals(1, first.get());
        assertEquals(1, others.get(0).get() + others.get(1).get());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-empty-tos").status());
    }

    @Test
    @DisplayName("#2894：本轮已写过文档或存过日程 → 不换模型，请用户先看改动")
    void afterAChangeNoOtherModelRuns() {
        for (String name : List.of("doc_replace_paragraph", "task_create")) {
            tool(name, false, true);
            var primary = script(PRIMARY, callsTool(name), empty(10, 2));
            var backup = script(BACKUP, answers("不该问到"));
            run("conv-empty-" + name, SCHEDULE_REQUEST);
            verify(toolRegistry).execute(eq(name), any(), any());
            assertEquals(List.of(2, 0), List.of(primary.get(), backup.get()), name);
            endsWith("conv-empty-" + name, "emptyAnswerAfterChange", EMPTY_AFTER_CHANGE_TEXT);
        }
    }

    @Test
    @DisplayName("#2894：只读工具和失败的工具没有改动任何东西，照样换模型")
    void readOnlyOrFailedToolsStillAllowTheSwitch() {
        tool("extract_file_text", true, true);
        tool("task_create", false, false);
        for (String name : List.of("extract_file_text", "task_create")) {
            script(PRIMARY, callsTool(name), empty(10, 2));
            var backup = script(BACKUP, answers("好的。"));
            run("conv-empty-after-" + name, SCHEDULE_REQUEST);
            verify(toolRegistry).execute(eq(name), any(), any());
            assertEquals(1, backup.get(), name);
            assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-after-" + name).status());
        }
    }

    @Test
    @DisplayName("#2894：自己的账户与境内平台不换模型，但说的是新文案")
    void ownAccountAndDomesticPlatformDoNotSwitch() {
        var backup = script(BACKUP, answers("不该问到"));
        when(chatModelFactory.usesOwnAccount()).thenReturn(true);
        when(chatModelFactory.resolveEffectiveModelId(any())).thenReturn(PRIMARY);
        when(chatModelFactory.effectiveModelSupportsTools(any())).thenReturn(true);
        script(PRIMARY, empty(10, 2));
        run("conv-empty-own");
        endsWith("conv-empty-own", "emptyAnswer", EMPTY_ANSWER_TEXT);

        when(chatModelFactory.usesOwnAccount()).thenReturn(false);
        when(chatModelFactory.isDomesticPlatform()).thenReturn(true);
        script(PRIMARY, empty(10, 2));
        run("conv-empty-cn");
        endsWith("conv-empty-cn", "emptyAnswer", EMPTY_ANSWER_TEXT);
        assertEquals(0, backup.get());
    }

    @Test
    @DisplayName("#2894：起跑模型零留存时，只换到同样零留存的备用模型")
    void theSwitchKeepsZeroRetention() {
        zdrList(PRIMARY, ZDR_BACKUP);
        failover.setModels(List.of(BACKUP, ZDR_BACKUP));
        script(PRIMARY, empty(10, 2));
        var retaining = script(BACKUP, answers("不该问到"));
        var zdr = script(ZDR_BACKUP, answers("好的。"));
        run("conv-empty-zdr");
        assertEquals(List.of(0, 1), List.of(retaining.get(), zdr.get()));
    }

    @Test
    @DisplayName("#2894：从 onComplete 来的空响应——已改动过东西或已换过一次就不重试，文案同上")
    void emptyCompletionUsesTheSameTextsAndDoesNotPayAgain() {
        Step blank = h -> h.onComplete(Response.from(AiMessage.from("")));
        tool("task_create", false, true);
        var primary = script(PRIMARY, callsTool("task_create"), blank);
        run("conv-blank-change", SCHEDULE_REQUEST);
        assertEquals(2, primary.get());
        endsWith("conv-blank-change", "emptyAnswerAfterChange", EMPTY_AFTER_CHANGE_TEXT);

        script(PRIMARY, empty(10, 2));
        var backup = script(BACKUP, blank);
        run("conv-blank-backup");
        assertEquals(1, backup.get());
        endsWith("conv-blank-backup", "emptyAnswer", EMPTY_ANSWER_TEXT);

        when(chatModelFactory.isDomesticPlatform()).thenReturn(true);
        script(PRIMARY, blank);
        run("conv-blank-cn");
        endsWith("conv-blank-cn", "emptyAnswer", EMPTY_ANSWER_TEXT);
    }

    @Test
    @DisplayName("#2894：交办运行拿到的原因与文案和对话里一致；写稿那一轮也不换成「草稿没有写成」")
    void anAssignmentRunShowsTheSameNotice() {
        failover.setModels(List.of());
        script(PRIMARY, empty(10, 2));
        run("assign-empty");
        assertEquals("emptyAnswer", orchestrator.takeAssignmentFailureKey("assign-empty"));

        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("assign-empty-draft", "r", 1);
        guard.assignmentRun = true;
        guard.assignmentDrafting = true;
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "handleStreamErrorTerminal", guard, "1", 7L,
                new OpenRouterStreamingChatModel.EmptyResponseException(null), LlmErrorClassifier.Kind.EMPTY_ANSWER, new StringBuilder());
        assertEquals("emptyAnswer", orchestrator.takeAssignmentFailureKey("assign-empty-draft"));
    }

    @Test
    @DisplayName("#2894：换过一次、改动过东西，两条都随重启检查点保存")
    void theSwitchAndTheChangeSurviveARestart() {
        for (boolean set : new boolean[]{true, false}) {
            AgentOrchestrator.RunGuard before = new AgentOrchestrator.RunGuard("c", "r", 1);
            before.emptyAnswerSwitched = set;
            before.emptyAnswerRoundPending = set;
            before.toolChangedSomething = set;
            Object snapshot = org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "snapshotRestartGuard", before);
            AgentOrchestrator.RunGuard after = new AgentOrchestrator.RunGuard("c", "r", 1);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "restoreRestartGuard", after, snapshot);
            assertEquals(set, after.emptyAnswerSwitched);
            assertEquals(set, after.emptyAnswerRoundPending);
            assertEquals(set, (boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "changedSomething", after));
        }
    }

    /** 工具真的执行后返回这段回执（不是只读工具）。 */
    private void writeTool(String name, String output) {
        when(toolRegistry.isReadOnlyTool(name)).thenReturn(false);
        when(toolRegistry.execute(eq(name), any(), any())).thenReturn(new ToolRegistry.ToolResult(output, null, true));
    }

    @Test
    @DisplayName("#2894 R1：换来的模型在接手的那一轮出 502 → 立刻收尾，不再安排重试")
    void emptyAnswerBackup502MustTerminateWithoutSchedulingAnotherRequest() {
        var primary = script(PRIMARY, empty(10, 2));
        var backup = script(BACKUP, fails("status code: 502 - upstream"));
        try {
            run("conv-empty-502");
            assertEquals(List.of(1, 1), List.of(primary.get(), backup.get()));
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-empty-502").status());
            assertFalse(allText().contains("秒后自动重试"), allText());
            assertFalse(errorEvent().contains("AI_EMPTY_ANSWER"), "说的是这一次的错：" + errorEvent());
        } finally {
            orchestrator.setCancelled("conv-empty-502");
        }
    }

    @Test
    @DisplayName("#2894 R1：换来的模型说上下文超限、压缩也确实能缩小 → 仍不再发请求")
    void theBlockedRoundIsNotReplayedAfterCompaction() {
        RunLoopCompactor shrinking = mock(RunLoopCompactor.class);
        when(shrinking.compact(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(shrinking.forceCompact(any(), any())).thenAnswer(inv -> new ArrayList<>(inv.<List<ChatMessage>>getArgument(0)));
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "runLoopCompactor", shrinking);
        Step overflow = fails("status code: 400 - This model's maximum context length is 131072 tokens. However, you requested 140000 tokens");

        // 对照：没有因空回答换过模型时，压缩后照常重放一次
        var ordinary = script(PRIMARY, overflow, answers("好的。"));
        run("conv-overflow-ordinary");
        assertEquals(2, ordinary.get());

        script(PRIMARY, empty(10, 2));
        var backup = script(BACKUP, overflow, answers("不该再问"));
        run("conv-empty-overflow");
        assertEquals(1, backup.get());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-empty-overflow").status());
    }

    @Test
    @DisplayName("#2894 R1：传输层问能不能重发——平时可以，换来的模型接手的那一轮不行，它跑完一轮之后又可以")
    void theResendCheckFollowsTheBlockedRound() {
        tool("extract_file_text", true, true);
        List<String> asked = new ArrayList<>();
        java.util.function.BiFunction<String, Step, Step> asking = (name, step) -> h -> {
            asked.add(name + "=" + ((ReasoningStreamingHandler) h).mayResend());
            step.accept(h);
        };
        script(PRIMARY, asking.apply("primary", empty(10, 2)));
        script(BACKUP, asking.apply("taken over", callsTool("extract_file_text")), asking.apply("next round", answers("好的。")));
        run("conv-empty-resend");
        assertEquals(List.of("primary=true", "taken over=false", "next round=true"), asked);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-resend").status());
    }

    @Test
    @DisplayName("#2894 R1：换来的模型跑完一轮之后再遇 503 → 常规重试照旧，仍不换第三个模型")
    void afterACompletedRoundTheOrdinaryRetryIsBack() throws Exception {
        failover.setModels(List.of(BACKUP, THIRD));
        tool("extract_file_text", true, true);
        script(PRIMARY, empty(10, 2));
        var backup = script(BACKUP, callsTool("extract_file_text"), fails("status code: 503 - upstream"), answers("好的。"));
        var third = script(THIRD, answers("不该问到"));
        run("conv-empty-later-502");
        assertTrue(allText().contains("秒后自动重试"), allText());
        long deadline = System.currentTimeMillis() + 40_000;
        while (runState.get("conv-empty-later-502").status() == AgentRunStateService.RunStatus.RUNNING
                && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertEquals(List.of(3, 0), List.of(backup.get(), third.get()));
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-later-502").status());
    }

    @Test
    @DisplayName("#3198：回答丢了（502）→ 这一问可能已经扣费，同一模型不重发、也不换备用模型；对照 503 照旧重试")
    void aLostAnswerIsNeverAskedAgain() {
        failover.setModels(List.of(BACKUP));
        var primary = script(PRIMARY, fails("status code: 502 - upstream"), answers("不该再问"));
        var backup = script(BACKUP, answers("不该问到"));
        run("conv-lost-answer");
        assertEquals(List.of(1, 0), List.of(primary.get(), backup.get()));
        assertFalse(allText().contains("秒后自动重试"), allText());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-lost-answer").status());
        assertTrue(errorEvent().endsWith(AiFailureNotices.tag("maybeProcessed")), errorEvent());

        script(PRIMARY, fails("status code: 503 - upstream"), answers("好的。"));
        run("conv-plain-failure");
        assertTrue(allText().contains("秒后自动重试"), allText());
    }

    @Test
    @DisplayName("#2894 R2：编辑器写入超时、结局未知 → 按可能改过算，不换模型")
    void anUncertainEditorWriteMustPreventEmptyAnswerFailover() {
        writeTool("doc_insert_at_cursor", EditorBridgeService.TIMEOUT_RESULT_JSON);
        var primary = script(PRIMARY, callsTool("doc_insert_at_cursor"), empty(10, 2));
        var backup = script(BACKUP, answers("不该问到"));
        run("conv-empty-uncertain");
        assertEquals(List.of(2, 0), List.of(primary.get(), backup.get()));
        endsWith("conv-empty-uncertain", "emptyAnswerAfterChange", EMPTY_AFTER_CHANGE_TEXT);
    }

    @Test
    @DisplayName("#2894 R2：工具执行中抛出来 → 同样按可能改过算")
    void aToolThatThrowsMayHaveChangedSomething() {
        when(toolRegistry.execute(eq("task_create"), any(), any())).thenThrow(new IllegalStateException("boom"));
        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("c", "r", 1);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "dispatchTool",
                        "task_create", "{}", 1L, "c", 7L, PRIMARY, guard));
        assertTrue(guard.toolChangedSomething);
    }

    @Test
    @DisplayName("#2894 R3：旧检查点没有这两个字段，不能当作没改过")
    void aLegacyCheckpointMustNotProveThereWereNoChanges() {
        com.fasterxml.jackson.databind.node.ObjectNode snapshot = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                orchestrator, "snapshotRestartGuard", new AgentOrchestrator.RunGuard("c", "r", 1));
        assertNotNull(snapshot.remove("changedSomething"));
        assertNotNull(snapshot.remove("emptyAnswerSwitched"));
        assertNotNull(snapshot.remove("emptyAnswerRoundPending"));
        AgentOrchestrator.RunGuard after = new AgentOrchestrator.RunGuard("c", "r", 1);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "restoreRestartGuard", after, snapshot);
        assertTrue((boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "changedSomething", after));
    }

    @Test
    @DisplayName("#2894 R4：要打开的就是已打开的那份文档，什么都没改")
    void openingTheAlreadyActiveDocumentIsNotAChange() {
        when(toolRegistry.resolve(any())).thenReturn(java.util.Optional.empty());
        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("c", "r", 1);
        guard.activeFileId = 33L;
        guard.activeFileName = "sample.docx";
        ToolRegistry.ToolResult result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "dispatchTool",
                "doc_open_file", "{\"fileId\":\"33\"}", 1L, "c", 7L, PRIMARY, guard);
        assertTrue(result.success());
        verify(toolRegistry, never()).execute(any(), any(), any());
        assertFalse((boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "changedSomething", guard));
    }

    @Test
    @DisplayName("#2894 R4：记计划、读技能说明、打开文档、声明「未改动」都不算改动；派子任务算")
    void toolsThatChangeNothingAllowTheSwitch() {
        writeTool("todo_write", "ok");
        writeTool("use_skill", "ok");
        writeTool("doc_open_file", "ok");
        writeTool("text_file_replace", ToolRegistry.ToolResult.UNCHANGED_PREFIX + "没有找到要替换的文字");
        for (String name : List.of("todo_write", "use_skill", "doc_open_file", "text_file_replace")) {
            script(PRIMARY, callsTool(name), empty(10, 2));
            var backup = script(BACKUP, answers("好的。"));
            run("conv-empty-nochange-" + name);
            verify(toolRegistry).execute(eq(name), any(), any());
            assertEquals(1, backup.get(), name);
            assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-empty-nochange-" + name).status());
        }

        writeTool("dispatch_subtask", "ok");
        script(PRIMARY, callsTool("dispatch_subtask"), empty(10, 2));
        var backup = script(BACKUP, answers("不该问到"));
        run("conv-empty-subtask");
        assertEquals(0, backup.get());
        endsWith("conv-empty-subtask", "emptyAnswerAfterChange", EMPTY_AFTER_CHANGE_TEXT);
    }

    @Test
    @DisplayName("#2894 R2：回执说「可能已执行」或「做了一部分」算改过；普通的拒绝与失败不算")
    void whichToolResultsMayHaveChangedSomething() {
        for (String output : List.of("ok",
                "Error executing tool: null",
                "Error: Python execution timed out (120s limit).",
                "Error: Python 沙箱执行失败（依赖本机 Docker）: x",
                "Error: Image insertion did not complete; inspect the target slide before continuing",
                "Error: transport_error: MCP connection failed or timed out.",
                "Error: {\"content\":[]}",
                "Error from MCP server: upstream closed",
                "Error: 第 3/5 个文件「丙」写入失败，已停止；此前已建成 2 个：甲、乙。失败原因：x",
                "Error: file 3/5 \"c\" failed, stopped; 2 file(s) were already created: a, b. Cause: x",
                "{\"error\":\"操作超时（60 秒）\"}",
                "{\"error\":\"x\",\"partialResult\":{\"rows\":2}}",
                "{\"error\":\"x\",\"errorCode\":\"SHEET_WRITE_PARTIAL\"}",
                "{\"error\":\"x\",\"created\":true}",
                "{\"error\":\"x\",\"replaced\":2}",
                "{\"error\":\"x\",\"hits\":[{\"slideNumber\":1}]}",
                EditorBridgeService.TIMEOUT_RESULT_JSON))
            assertTrue(AgentOrchestrator.mayHaveChanged(new ToolRegistry.ToolResult(output, null, true)), output);
        for (String output : List.of("Error: file not found",
                "错误：缺少参数 title",
                "Error: invalid_arguments: Invalid MCP arguments.",
                "Error from MCP server: 1 validation error for call[search]",
                "Error: 第 1/5 个文件「甲」写入失败，已停止；此前已建成 0 个：。失败原因：x",
                "Error: file 1/5 \"a\" failed, stopped; 0 file(s) were already created: . Cause: x",
                "{\"error\":\"没有打开的文档\"}",
                "{\"error\":\"x\",\"created\":false,\"replaced\":0,\"hits\":[]}",
                ToolRegistry.ToolResult.UNCHANGED_PREFIX + "没有找到"))
            assertFalse(AgentOrchestrator.mayHaveChanged(new ToolRegistry.ToolResult(output, null, true)), output);
        assertFalse(AgentOrchestrator.mayHaveChanged(new ToolRegistry.ToolResult("ok", null, false)), "没有这个工具");
    }

    /** The mark is saved while this turn's history is being read, after the check made when the turn started. */
    private java.util.concurrent.atomic.AtomicBoolean markDuringTheHistoryRead(String conversationId) {
        var marked = new java.util.concurrent.atomic.AtomicBoolean();
        when(messages.localOnly(conversationId)).thenAnswer(i -> marked.get());
        ContextAssemblerService assembler = (ContextAssemblerService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "contextAssemblerService");
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            marked.set(true);
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), AiMessage.from("SYNTHETIC-NOTE-3009"), UserMessage.from("继续")));
        });
        return marked;
    }

    @Test
    @DisplayName("dev-board#3009: the last turn saves an answer from closed notes while this one reads the chat: no cloud model is asked, the backup included")
    void historyMarkedWhileItIsReadReachesNoCloudModel() {
        var marked = markDuringTheHistoryRead("conv-late-mark");
        var check = mock(LocalModelCheck.class);
        when(check.require(any(), any())).thenThrow(new LocalModelCheck.NotLocalException());
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "localModelCheck", check);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var model = continuationModel(asked);
        when(chatModelFactory.getStreamingChatModel(any())).thenReturn(model);

        run("conv-late-mark");

        assertTrue(marked.get());
        assertEquals(0, asked.get());
        verify(chatModelFactory, never()).getStreamingChatModel(BACKUP);
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-late-mark").status());
    }

    @Test
    @DisplayName("dev-board#3009: the model on this computer fails: the turn ends there, it does not move to a cloud backup")
    void aLocalTurnThatFailsIsNotRetriedOnACloudModel() {
        when(messages.localOnly("conv-local-fails")).thenReturn(true);
        var check = mock(LocalModelCheck.class);
        when(check.isLocal(PRIMARY)).thenReturn(true);
        when(check.require(eq(PRIMARY), any())).thenAnswer(i -> ((java.util.function.Supplier<?>) i.getArgument(1)).get());
        when(check.require(eq(BACKUP), any())).thenThrow(new LocalModelCheck.NotLocalException());
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "localModelCheck", check);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var backup = continuationModel(asked);
        when(chatModelFactory.getStreamingChatModel(PRIMARY)).thenReturn(new FailingModel(new RuntimeException("status code: 404 - model not found")));
        when(chatModelFactory.getStreamingChatModel(BACKUP)).thenReturn(backup);

        run("conv-local-fails");

        assertEquals(0, asked.get());
        assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-local-fails").status());
    }

    /** 用真实的 ChatModelFactory 跑站点 + 通道连接判定，仅把流式模型本身替换成本地脚本桩（dev-board#3172）。 */
    private void useRealPlatformFactory(boolean domesticSite, PlatformAiKeyService.Resolved connection) {
        com.checkba.config.AiModelProperties props = new com.checkba.config.AiModelProperties();
        props.setProvider(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        com.checkba.service.SystemSettingService settings = mock(com.checkba.service.SystemSettingService.class);
        when(settings.get(any(), any())).thenAnswer(i -> i.getArgument(1));
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.isBailian()).thenReturn(domesticSite);
        when(channel.connection()).thenReturn(connection);
        ChatModelFactory spyFactory = org.mockito.Mockito.spy(new ChatModelFactory(
                props, settings, channel, mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(com.checkba.service.telemetry.TelemetryService.class)));
        doAnswer(i -> i.getArgument(0)).when(spyFactory).resolveEffectiveModelId(any());
        org.mockito.Mockito.doReturn(false).when(spyFactory).notOffered(any());
        org.mockito.Mockito.doReturn(false).when(spyFactory).usesOwnAccount();
        org.mockito.Mockito.doReturn(false).when(spyFactory).intlPlatform();
        this.chatModelFactory = spyFactory;
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "chatModelFactory", spyFactory);
    }

    private static Step fails503() {
        return h -> h.onError(new dev.ai4j.openai4j.OpenAiHttpException(
                503, "{\"error\":\"service_unavailable\",\"message\":\"The service is updating, please try again in a moment.\"}"));
    }

    @Test
    @DisplayName("dev-board#3172：国际站走官网网关的律所账户收到 503 时只发 1 次，不重试也不换模型")
    void intlFirmGateway503NeverRetriesOrSwitchesModel() {
        useRealPlatformFactory(false, new PlatformAiKeyService.Resolved(
                "awdai_firm_synthetic", "fp", null, "bailian", "https://workdeck.ai/api/account/ai/v1", PRIMARY));
        var primary = script(PRIMARY, fails503());
        var backup = script(BACKUP, answers("不该问到"));
        try {
            run("conv-intl-firm-503");
            assertEquals(1, primary.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-intl-firm-503").status());
            assertFalse(allText().contains("自动重试"), allText());
        } finally {
            orchestrator.setCancelled("conv-intl-firm-503");
        }

        var emptyPrimary = script(PRIMARY, h -> h.onComplete(Response.from(AiMessage.from(""))));
        try {
            run("conv-intl-firm-empty");
            assertEquals(1, emptyPrimary.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-intl-firm-empty").status());
            assertFalse(allText().contains("自动重试"), allText());
        } finally {
            orchestrator.setCancelled("conv-intl-firm-empty");
        }
    }

    @Test
    @DisplayName("dev-board#3172：国内站收到 503 仍只发 1 次，不重试也不换模型")
    void domesticPlatform503StillSendsOnlyOnce() {
        useRealPlatformFactory(true, new PlatformAiKeyService.Resolved(
                "awdai_cn_synthetic", "fp", null, "bailian", "https://www.aiworkdeck.com/api/account/ai/v1", PRIMARY));
        var primary = script(PRIMARY, fails503());
        var backup = script(BACKUP, answers("不该问到"));
        try {
            run("conv-cn-503");
            assertEquals(1, primary.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-cn-503").status());
            assertFalse(allText().contains("自动重试"), allText());
        } finally {
            orchestrator.setCancelled("conv-cn-503");
        }
    }

    @Test
    @DisplayName("dev-board#3172：国际站普通直连账户收到 503 仍按原来自动重试")
    void intlOrdinaryDirectAccountStillRetriesOn503() throws Exception {
        useRealPlatformFactory(false, new PlatformAiKeyService.Resolved(
                "sk-or-v1-ordinary", "fp", null, "openrouter", null, PRIMARY));
        var primary = script(PRIMARY, fails503(), answers("重试后已恢复"));
        var backup = script(BACKUP, answers("不该换模型"));
        try {
            run("conv-intl-ordinary-503");
            assertTrue(allText().contains("8 秒后自动重试"), allText());
            long deadline = System.currentTimeMillis() + 30_000;
            while (runState.get("conv-intl-ordinary-503").status() == AgentRunStateService.RunStatus.RUNNING
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(2, primary.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-intl-ordinary-503").status());
            assertTrue(allText().contains("重试后已恢复"), allText());
        } finally {
            orchestrator.setCancelled("conv-intl-ordinary-503");
        }
    }

    @Test
    @DisplayName("dev-board#3172：官网网关 409 service_unavailable 还没出字时不重发、不换模型，发专属提示；别家 409 保持原样")
    void gateway409ServiceUnavailableShowsUncertainNoticeWithoutRetryWhileOther409StaysUnknown() {
        useRealPlatformFactory(false, new PlatformAiKeyService.Resolved(
                "awdai_firm_synthetic", "fp", null, "bailian", "https://workdeck.ai/api/account/ai/v1", PRIMARY));
        String unfinished409 = "{\"error\":\"service_unavailable\",\"message\":\"The server did not finish responding. Your request may already have been processed. Please check the result before trying again.\"}";
        var primary409 = script(PRIMARY, h -> h.onError(new dev.ai4j.openai4j.OpenAiHttpException(409, unfinished409)));
        var backup = script(BACKUP, answers("不该换模型"));
        try {
            run("conv-gateway-409");
            assertEquals(1, primary409.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-gateway-409").status());
            assertFalse(allText().contains("自动重试"), allText());
            assertTrue(allText().contains("[AI_NOTICE:requestOutcomeUncertain]"), allText());
            assertFalse(allText().contains("[AI_NOTICE:unknown]"), allText());
        } finally {
            orchestrator.setCancelled("conv-gateway-409");
        }

        sseData.clear();
        sseEvents.clear();
        var other409 = script(PRIMARY, h -> h.onError(new dev.ai4j.openai4j.OpenAiHttpException(
                409, "{\"error\":\"conflict\",\"message\":\"Resource conflict\"}")));
        try {
            run("conv-other-409");
            assertEquals(1, other409.get());
            assertEquals(0, backup.get());
            assertEquals(AgentRunStateService.RunStatus.ERROR, runState.get("conv-other-409").status());
            assertTrue(allText().contains("[AI_NOTICE:unknown]"), allText());
            assertFalse(allText().contains("[AI_NOTICE:requestOutcomeUncertain]"), allText());
        } finally {
            orchestrator.setCancelled("conv-other-409");
        }
    }

    @Test
    @DisplayName("dev-board#3172 Item 11：网站网关超时/断线/半截断/502/usage_pending 503/409 request_already_submitted 均发 requestOutcomeUncertain 且不叠 AI_NETWORK_UNREACHABLE；DNS/连接被拒仍发 AI_NETWORK_UNREACHABLE")
    void websiteGatewayFailureKindsMapToExactNoticesWithoutMixingUnsentNetworkErrors() {
        useRealPlatformFactory(false, new PlatformAiKeyService.Resolved(
                "awdai_firm_synthetic", "fp", null, "bailian", "https://workdeck.ai/api/account/ai/v1", PRIMARY));

        List<java.util.Map.Entry<String, Throwable>> uncertainCases = List.of(
                java.util.Map.entry("timeout", new java.net.SocketTimeoutException("Read timed out")),
                java.util.Map.entry("disconnect", new java.net.SocketException("Connection reset")),
                java.util.Map.entry("502", new dev.ai4j.openai4j.OpenAiHttpException(502,
                        "{\"error\":{\"code\":\"upstream_failed\",\"type\":\"upstream_failed\",\"message\":\"模型服务暂时不可用\"}}")),
                java.util.Map.entry("503-usage-pending-nested", new dev.ai4j.openai4j.OpenAiHttpException(503,
                        "{\"error\":{\"code\":\"usage_pending\",\"type\":\"usage_pending\",\"message\":\"本次用量待核对，可到账户页查看\"}}")),
                java.util.Map.entry("sse-500-usage-pending", new dev.ai4j.openai4j.OpenAiHttpException(500,
                        "{\"error\":{\"code\":\"usage_pending\",\"type\":\"usage_pending\",\"message\":\"本次用量待核对，可到账户页查看\"}}")),
                java.util.Map.entry("sse-500-upstream-failed", new dev.ai4j.openai4j.OpenAiHttpException(500,
                        "{\"error\":{\"code\":\"upstream_failed\",\"type\":\"upstream_failed\",\"message\":\"模型服务暂时不可用\"}}")),
                java.util.Map.entry("409-already-submitted-nested", new dev.ai4j.openai4j.OpenAiHttpException(409,
                        "{\"error\":{\"code\":\"request_already_submitted\",\"type\":\"request_already_submitted\",\"message\":\"该请求已受理，请勿重复提交\"}}")),
                java.util.Map.entry("409-id-conflict-nested", new dev.ai4j.openai4j.OpenAiHttpException(409,
                        "{\"error\":{\"code\":\"request_id_conflict\",\"type\":\"request_id_conflict\",\"message\":\"请求编号已用于其他内容\"}}"))
        );
        for (var entry : uncertainCases) {
            sseData.clear();
            sseEvents.clear();
            String cid = "conv-gw-uncertain-" + entry.getKey();
            var primary = script(PRIMARY, h -> h.onError(entry.getValue()));
            try {
                run(cid);
                assertEquals(1, primary.get(), entry.getKey());
                String err = errorEvent();
                assertTrue(err.endsWith("[AI_NOTICE:requestOutcomeUncertain]"), entry.getKey() + ": " + err);
                assertFalse(err.contains("AI_NETWORK_UNREACHABLE"), entry.getKey() + " must not be masked by network marker: " + err);
            } finally {
                orchestrator.setCancelled(cid);
            }
        }

        // Mid-stream cut (partial text already streamed before disconnect) -> still [AI_NOTICE:requestOutcomeUncertain] without AI_NETWORK_UNREACHABLE
        sseData.clear();
        sseEvents.clear();
        var midCut = script(PRIMARY, h -> {
            h.onNext("部分回答");
            h.onError(new java.net.SocketException("Connection reset"));
        });
        try {
            run("conv-gw-mid-cut");
            assertEquals(1, midCut.get());
            String err = errorEvent();
            assertTrue(err.endsWith("[AI_NOTICE:requestOutcomeUncertain]"), "mid-stream cut: " + err);
            assertFalse(err.contains("AI_NETWORK_UNREACHABLE"), "mid-stream cut must not carry network marker: " + err);
        } finally {
            orchestrator.setCancelled("conv-gw-mid-cut");
        }

        // Unsent failures (DNS / connect refused / connect timed out) -> still AI_NETWORK_UNREACHABLE + [AI_NOTICE:networkUnreachable]
        List<java.util.Map.Entry<String, Throwable>> unsentCases = List.of(
                java.util.Map.entry("dns", new java.net.UnknownHostException("workdeck.ai")),
                java.util.Map.entry("conn-refused", new java.net.ConnectException("Connection refused")),
                java.util.Map.entry("connect-timeout", new java.net.SocketTimeoutException("connect timed out"))
        );
        for (var entry : unsentCases) {
            sseData.clear();
            sseEvents.clear();
            String cid = "conv-gw-unsent-" + entry.getKey();
            var primary = script(PRIMARY, h -> h.onError(entry.getValue()));
            try {
                run(cid);
                assertEquals(1, primary.get(), entry.getKey());
                String err = errorEvent();
                assertTrue(err.contains("AI_NETWORK_UNREACHABLE"), entry.getKey() + ": " + err);
                assertTrue(err.endsWith("[AI_NOTICE:networkUnreachable]"), entry.getKey() + ": " + err);
            } finally {
                orchestrator.setCancelled(cid);
            }
        }
    }
}
