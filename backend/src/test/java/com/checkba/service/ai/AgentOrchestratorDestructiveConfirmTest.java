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
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;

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
 * 破坏性工具确认闸（agent-app-control P2-1）：destructive 工具分发前暂停、发 ask_user 卡；
 * 答「执行」按原参数重放一次，其他答复告诉模型已取消。原生与 XML 两条路径同口径。
 */
class AgentOrchestratorDestructiveConfirmTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String ARGS = "{\"targetsJson\":\"[\\\"合同草稿.docx\\\"]\"}";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ToolRegistry toolRegistry;
    private XmlToolCallParser parser;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private ProjectFileService projectFiles;
    private EditorBridgeService editorBridge;
    private ProjectAiMessageService messageService;

    private static final AiMessage CONNECT_FAILS = AiMessage.from("<connect fails>");
    private static final AiMessage EMPTY_REPLY = AiMessage.from("<empty reply>");

    private static boolean anyMessageContains(ScriptModel model, String text) {
        return model.sent.stream().flatMap(List::stream).anyMatch(m -> String.valueOf(m).contains(text));
    }

    /** Retries run on a timer: wait until the run has settled (no active run) after at least {@code calls} requests. */
    private void awaitSettled(String conversationId, ScriptModel model, int calls, long timeoutMs) throws InterruptedException {
        long until = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < until) {
            if (model.calls.get() >= calls && orchestrator.activeRunId(conversationId) == null) {
                Thread.sleep(200);
                if (orchestrator.activeRunId(conversationId) == null) return;
            }
            Thread.sleep(100);
        }
        org.junit.jupiter.api.Assertions.fail("run " + conversationId + " did not settle: " + model.calls.get() + " requests");
    }

    private static class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        volatile List<ChatMessage> lastMessages = List.of();
        final List<List<ChatMessage>> sent = new CopyOnWriteArrayList<>();
        final List<Integer> toolsOffered = new CopyOnWriteArrayList<>();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            if (toolsOffered.size() < sent.size() + 1) toolsOffered.add(0);
            lastMessages = new ArrayList<>(messages);
            sent.add(new ArrayList<>(messages));
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg == CONNECT_FAILS) {   // a retryable error before any token (NETWORK_UNREACHABLE: one retry after 2 s)
                handler.onError(new java.net.ConnectException("Connection refused"));
                return;
            }
            if (msg == EMPTY_REPLY) {     // an empty response: retried as a transient error
                handler.onComplete(Response.from(AiMessage.from("")));
                return;
            }
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            toolsOffered.add(tools == null ? 0 : tools.size());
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
        when(messageService.conversationScopeOf(org.mockito.ArgumentMatchers.startsWith("assign-run")))
                .thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("把合同草稿.docx删了"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.requiresConfirmation("move_to_trash")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("trashed: 1", null, true));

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
                projectFiles = mock(ProjectFileService.class), editorBridge = mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, String message, AiMessage... script) {
        return run(false, conversationId, message, script);
    }

    /** 从手机或网页发来的一条（dev-board#1918）。 */
    private ScriptModel runRemote(String conversationId, String message, AiMessage... script) {
        return run(true, conversationId, message, script);
    }

    private ScriptModel run(boolean remote, String conversationId, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        request.setRemoteReadOnly(remote);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private static AiMessage trashCall() {
        return AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name("move_to_trash").arguments(ARGS).build()));
    }

    private String askUserEvent() {
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("ask_user".equals(sseEvents.get(i))) return sseData.get(i);
        }
        return null;
    }

    private static String answer(String eventJson, String label) {
        String id = cn.hutool.json.JSONUtil.parseObj(eventJson).getStr("id");
        return "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- " + label + "\n</ask_user_answer>";
    }

    private static String lastUserText(ScriptModel model) {
        List<ChatMessage> m = model.lastMessages;
        return dev.langchain4j.data.message.UserMessage.class.cast(m.get(m.size() - 1)).singleText();
    }

    private void assertGateCard(ScriptModel model, String conv) {
        assertEquals(1, model.calls.get(), "暂停确认后不得递归下一轮");
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
        assertEquals(AgentRunStateService.RunStatus.AWAITING_INPUT, runState.get(conv).status());
        String card = askUserEvent();
        assertNotNull(card, "应发出 ask_user 卡");
        var json = cn.hutool.json.JSONUtil.parseObj(card);
        assertTrue(json.getStr("question").startsWith("确认执行「"), json.getStr("question"));
        assertTrue(json.getStr("question").contains("合同草稿.docx"), json.getStr("question"));
        assertFalse(json.getStr("question").contains("targetsJson"), "dev-board#2109：不回显参数名 " + json.getStr("question"));
        assertEquals(List.of("执行", "取消"), json.getJSONArray("options").stream()
                .map(o -> ((cn.hutool.json.JSONObject) o).getStr("label")).toList());
    }

    @Test
    @DisplayName("原生路径：destructive 工具不执行，发确认卡并停在 AWAITING_INPUT")
    void nativeDestructiveCallPausesWithConfirmCard() {
        ScriptModel model = run("conv-n1", "把合同草稿.docx删了", trashCall(), AiMessage.from("不该被用到"));
        assertGateCard(model, "conv-n1");
    }

    @Test
    @DisplayName("答「执行」：以原参数重放恰好一次，结果交给模型；再答同一张卡不会重复执行")
    void approvalReplaysOriginalArgsExactlyOnce() {
        ScriptModel first = run("conv-n2", "把合同草稿.docx删了", trashCall());
        String card = askUserEvent();
        assertNotNull(card);
        ScriptModel second = run("conv-n2", answer(card, "执行"), AiMessage.from("已移入回收站"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), eq(ARGS), any());
        assertTrue(lastUserText(second).contains("trashed: 1"), lastUserText(second));
        // 同一张卡的答复重复到达：挂起调用已被取走，不再执行
        run("conv-n2", answer(card, "执行"), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), any(), any());
    }

    @Test
    @DisplayName("繁体界面：按钮显示「執行」，点了就按原参数执行一次（dev-board#2588）")
    void traditionalChineseApprovalRunsTheCall() {
        com.checkba.service.AppLanguageScope.run("zh-TW", () -> run("conv-hant", "把合同草稿.docx刪了", trashCall()));
        String card = askUserEvent();
        String label = cn.hutool.json.JSONUtil.parseObj(card).getJSONArray("options").getJSONObject(0).getStr("label");
        assertEquals("執行", label);
        run("conv-hant", answer(card, label), AiMessage.from("好"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), eq(ARGS), any());
    }

    @Test
    @DisplayName("答「取消」（或「其他」自由输入）：不执行，模型被告知用户取消了")
    void cancelAndFreeTextNeverExecute() {
        run("conv-n3", "把合同草稿.docx删了", trashCall());
        String card = askUserEvent();
        ScriptModel second = run("conv-n3", answer(card, "取消"), AiMessage.from("好，已取消"));
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
        assertTrue(lastUserText(second).contains("用户取消了「"), lastUserText(second));

        sseEvents.clear(); sseData.clear();
        run("conv-n4", "把合同草稿.docx删了", trashCall());
        String card2 = askUserEvent();
        String id = cn.hutool.json.JSONUtil.parseObj(card2).getStr("id");
        run("conv-n4", "<ask_user_answer id=\"" + id + "\">\nOther: 先别删\n</ask_user_answer>", AiMessage.from("好"));
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
    }

    @Test
    @DisplayName("XML 兜底路径同口径：不执行、发确认卡；答执行后重放一次")
    void xmlPathIsGatedToo() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("move_to_trash"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "move_to_trash", ARGS, "move_to_trash(...)", null)));
        ScriptModel model = run("conv-x1", "把合同草稿.docx删了",
                AiMessage.from("<tool_code>move_to_trash(targetsJson='[\"合同草稿.docx\"]')</tool_code>"),
                AiMessage.from("不该被用到"));
        assertGateCard(model, "conv-x1");

        String card = askUserEvent();
        when(parser.containsToolCall(any())).thenReturn(false);
        run("conv-x1", answer(card, "执行"), AiMessage.from("完成"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), eq(ARGS), any());
    }

    @Test
    @DisplayName("非破坏性工具不受影响：直接执行，无确认卡")
    void nonDestructiveToolRunsWithoutCard() {
        run("conv-r1", "读一下", AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name("read_document").arguments("{\"fileId\":\"12\"}").build())), AiMessage.from("读完了"));
        verify(toolRegistry, times(1)).execute(eq("read_document"), any(), any());
        assertNull(askUserEvent());
    }

    // ---------------------------------------------------------------- 第一次用到按次收费的服务（dev-board#2827）

    private static final String LAW_ARGS = "{\"query\":\"违约金过高\"}";
    private final java.util.Map<String, String> settings = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile String pricing = "{\"pricing\":[{\"service\":\"pkulaw\",\"op\":\"*\",\"unit\":\"call\",\"enabled\":true,\"creditsPerUnit\":60}]}";
    private com.checkba.service.ai.mcp.UserMcpConnectionService ownConnections;

    private com.checkba.service.account.AccountService reviewAccount;
    private volatile String paidSite = "cn";
    /** 每次真正调用法律检索时，允许花的是哪个账户（null = 不限）。 */
    private final List<String> spentAs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private void paidServices() {
        com.checkba.service.SystemSettingService store = mock(com.checkba.service.SystemSettingService.class);
        when(store.get(anyString(), any())).thenAnswer(inv -> settings.getOrDefault(inv.<String>getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> settings.put(inv.getArgument(0), inv.getArgument(1))).when(store).set(anyString(), any());
        var account = mock(com.checkba.service.account.AccountService.class);
        reviewAccount = account;
        when(account.currentKeyOrNull()).thenReturn("awdk_test");
        var gateway = mock(com.checkba.service.platform.PlatformGatewayClient.class);
        when(gateway.getPricing(org.mockito.ArgumentMatchers.anyInt())).thenAnswer(inv -> {
            if (pricing == null) throw new IllegalStateException("website does not answer");
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(pricing);
        });
        var site = mock(com.checkba.service.site.SiteProfileService.class);
        when(site.currentSite()).thenAnswer(inv -> paidSite);
        // Key 的写法「账户/第几次登录」
        when(account.payer()).thenAnswer(inv -> {
            String key = account.currentKeyOrNull();
            return key == null ? "" : paidSite + ":" + key.split("/")[0] + "#" + key;
        });
        ownConnections = mock(com.checkba.service.ai.mcp.UserMcpConnectionService.class);
        var prices = new com.checkba.service.platform.PaidServicePrices(
                new com.checkba.service.platform.ExternalProviderResolver(store, true), store, account, gateway, site);
        prices.setUserConnections(ownConnections);
        orchestrator.setPaidServicePrices(prices);
        when(toolRegistry.hasTool("law_search")).thenReturn(true);
        when(toolRegistry.execute(eq("law_search"), any(), any())).thenAnswer(inv -> {
            spentAs.add(String.valueOf(com.checkba.service.platform.PaidCallScope.payer()));
            return new ToolRegistry.ToolResult("民法典第五百八十五条", null, true);
        });
    }

    private static AiMessage lawCall() {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("l1").name("law_search").arguments(LAW_ARGS).build()));
    }

    private static List<String> labels(String card) {
        return cn.hutool.json.JSONUtil.parseObj(card).getJSONArray("options").stream()
                .map(o -> ((cn.hutool.json.JSONObject) o).getStr("label")).toList();
    }

    private void assertAskedPrice(ScriptModel model, String conv) {
        assertEquals(1, model.calls.get(), "问了价格就停下");
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
        assertEquals(AgentRunStateService.RunStatus.AWAITING_INPUT, runState.get(conv).status());
        String question = cn.hutool.json.JSONUtil.parseObj(askUserEvent()).getStr("question");
        assertTrue(question.contains("法规、案例检索") && question.contains("¥0.6 / 次"), question);
        assertEquals(List.of("继续", "先不用"), labels(askUserEvent()));
    }

    @Test
    @DisplayName("第一次用收费的法律检索：先给价格并停下，一次也不调用；点「继续」按原参数调一次，之后不再问")
    void firstPaidLookupShowsThePriceBeforeAnyCall() {
        paidServices();
        assertAskedPrice(run("conv-p1", "查一下违约金", lawCall(), AiMessage.from("不该被用到")), "conv-p1");

        ScriptModel second = run("conv-p1", answer(askUserEvent(), "继续"), AiMessage.from("查到了"));
        verify(toolRegistry, times(1)).execute(eq("law_search"), eq(LAW_ARGS), any());
        assertTrue(lastUserText(second).contains("民法典第五百八十五条"), lastUserText(second));

        sseEvents.clear(); sseData.clear();
        run("conv-p2", "再查一次", lawCall(), AiMessage.from("查到了"));
        assertNull(askUserEvent(), "看过价格的服务不再停");
        verify(toolRegistry, times(2)).execute(eq("law_search"), eq(LAW_ARGS), any());
    }

    @Test
    @DisplayName("收费前的价格卡：XML 路径同口径")
    void xmlPathShowsThePriceToo() {
        paidServices();
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("law_search"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "law_search", LAW_ARGS, "law_search(...)", null)));
        assertAskedPrice(run("conv-p3", "查一下违约金", AiMessage.from("<tool_code>law_search(query='违约金过高')</tool_code>")), "conv-p3");
    }

    @Test
    @DisplayName("点「先不用」或另写一句：不调用、不扣费，下次还问")
    void notNowNeverCallsThePaidService() {
        paidServices();
        run("conv-p4", "查一下违约金", lawCall());
        String card = askUserEvent();
        ScriptModel second = run("conv-p4", answer(card, "先不用"), AiMessage.from("好"));
        assertTrue(lastUserText(second).contains("没有扣费"), lastUserText(second));
        // 删除确认的「执行」不能当作同意价格
        sseEvents.clear(); sseData.clear();
        run("conv-p5", "查一下违约金", lawCall());
        run("conv-p5", answer(askUserEvent(), "执行"), AiMessage.from("好"));
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
        sseEvents.clear(); sseData.clear();
        run("conv-p6", "查一下违约金", lawCall());
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("查不到价格：说没有扣费，给「重试」「先不用」，不调用；重试查到价格后仍先看价格再调用")
    void unknownPriceNeverCallsThePaidService() {
        paidServices();
        String known = pricing;
        pricing = null;
        run("conv-p7", "查一下违约金", lawCall());
        String card = askUserEvent();
        String question = cn.hutool.json.JSONUtil.parseObj(card).getStr("question");
        assertTrue(question.contains("暂时查不到价格，没有扣费"), question);
        assertFalse(question.contains("¥"), question);
        assertEquals(List.of("重试", "先不用"), labels(card));

        pricing = known;
        sseEvents.clear(); sseData.clear();
        ScriptModel retry = run("conv-p7", answer(card, "重试"), AiMessage.from("不该被用到"));
        assertEquals(0, retry.calls.get(), "重试只是再问一次价格");
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
        assertEquals(List.of("继续", "先不用"), labels(askUserEvent()));
        run("conv-p7", answer(askUserEvent(), "继续"), AiMessage.from("查到了"));
        verify(toolRegistry, times(1)).execute(eq("law_search"), eq(LAW_ARGS), any());
    }

    @Test
    @DisplayName("这个站点没有开放的服务：官网会拒绝、不扣费，不拿价格卡挡住")
    void aServiceThatIsNotSoldIsNotAsked() {
        paidServices();
        pricing = "{\"pricing\":[{\"service\":\"pkulaw\",\"op\":\"*\",\"enabled\":false,\"creditsPerUnit\":60}]}";
        run("conv-p9", "查一下违约金", lawCall(), AiMessage.from("没有开放"));
        assertNull(askUserEvent());
        verify(toolRegistry, times(1)).execute(eq("law_search"), any(), any());
    }

    @Test
    @DisplayName("用户自己接的账号不从余额扣，不问价格")
    void ownConnectionIsNotAsked() {
        paidServices();
        when(ownConnections.hasOverride("pkulaw")).thenReturn(true);
        run("conv-p8", "查一下违约金", lawCall(), AiMessage.from("查到了"));
        assertNull(askUserEvent());
        verify(toolRegistry, times(1)).execute(eq("law_search"), any(), any());
    }

    private static final String ASK_ON_COMPUTER = "还没有在电脑上同意过价格";

    @Test
    @DisplayName("远程一轮、价格没在电脑上同意过：不出价格卡、不调用，说到电脑上完成；同意过的照旧查，用的是同意过的账户")
    void aRemoteTurnNeverAsksForAPrice() {
        paidServices();
        ScriptModel model = runRemote("conv-r1", "查一下违约金", lawCall(), AiMessage.from("要在电脑上查"));
        assertNull(askUserEvent(), "远程不出价格卡");
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
        assertTrue(anyMessageContains(model, ASK_ON_COMPUTER) && anyMessageContains(model, "不要重试"));

        settings.put("price.agreed.cn:awdk_test.pkulaw", "true");
        runRemote("conv-r2", "查一下违约金", lawCall(), AiMessage.from("查到了"));
        assertNull(askUserEvent());
        assertEquals(List.of("cn:awdk_test#awdk_test"), spentAs);
    }

    @Test
    @DisplayName("远程一轮的价格：XML 路径同口径")
    void aRemoteTurnNeverAsksForAPriceOnTheXmlPath() {
        paidServices();
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("law_search"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "law_search", LAW_ARGS, "law_search(...)", null)));
        ScriptModel model = runRemote("conv-r3", "查一下违约金",
                AiMessage.from("<tool_code>law_search(query='违约金过高')</tool_code>"), AiMessage.from("要在电脑上查"));
        assertNull(askUserEvent());
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
        assertTrue(anyMessageContains(model, ASK_ON_COMPUTER));
    }

    @Test
    @DisplayName("电脑上弹的价格卡在手机上点「继续」：不算同意，不记、不调用、不扣费，也不另出卡")
    void continuingAPriceCardRemotelyIsNotConsent() {
        paidServices();
        run("conv-r4", "查一下违约金", lawCall());
        String card = askUserEvent();
        assertNotNull(card);
        sseEvents.clear(); sseData.clear();
        ScriptModel model = runRemote("conv-r4", answer(card, "继续"), AiMessage.from("好"));
        assertTrue(spentAs.isEmpty(), spentAs.toString());
        assertFalse(settings.keySet().toString().contains("price.agreed"), settings.toString());
        assertNull(askUserEvent());
        assertTrue(anyMessageContains(model, ASK_ON_COMPUTER));

        // 卡是给 A 看的，现在是以前同意过的 B：远程同样不调用
        settings.put("price.agreed.cn:b.pkulaw", "true");
        String another = askedCard("conv-r5");
        when(reviewAccount.currentKeyOrNull()).thenReturn("b");
        sseEvents.clear(); sseData.clear();
        runRemote("conv-r5", answer(another, "继续"), AiMessage.from("好"));
        assertTrue(spentAs.isEmpty(), spentAs.toString());
        assertNull(askUserEvent());
    }

    // ---------------------------------------------------------------- 留不下修订痕迹（dev-board#2839）

    private static AskUserQuestion untrackedQuestion() {
        return AskUserQuestion.of("要直接改吗？", "[\"直接改\",\"只写批注\",\"不要动\"]", false, "确认", "editor-track-abc").withoutOther();
    }

    private void assertAskedAboutTracking(ScriptModel model, String conv) {
        assertEquals(1, model.calls.get(), "问了律师就停下，不再请求模型");
        verify(toolRegistry, times(1)).execute(eq("doc_find_replace"), any(), any());
        verify(toolRegistry, never()).execute(eq("doc_delete_text"), any(), any());
        assertEquals(AgentRunStateService.RunStatus.AWAITING_INPUT, runState.get(conv).status());
        assertNotNull(askUserEvent());
        assertTrue(askUserEvent().contains("editor-track-abc"));
    }

    @Test
    @DisplayName("编辑器因留不下修订没写：问律师并停下，同一批后面的改动不执行；答复后不重放，模型收到现状")
    void untrackedRefusalAsksAndStops() {
        when(toolRegistry.execute(eq("doc_find_replace"), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\"error\":\"x\"}", null, false));
        when(editorBridge.takeUntrackedQuestion("conv-u1")).thenReturn(null, untrackedQuestion(), null);
        ScriptModel model = run("conv-u1", "把甲方改成买方", AiMessage.from(List.of(
                ToolExecutionRequest.builder().id("t1").name("doc_find_replace").arguments("{}").build(),
                ToolExecutionRequest.builder().id("t2").name("doc_delete_text").arguments("{}").build())), AiMessage.from("不该被用到"));
        assertAskedAboutTracking(model, "conv-u1");

        String reply = answer(askUserEvent(), "直接改");
        when(editorBridge.applyUntrackedAnswer("conv-u1", reply)).thenReturn("还没有写入，重新调用");
        ScriptModel second = run("conv-u1", reply, AiMessage.from("好"));
        assertEquals("还没有写入，重新调用", lastUserText(second));
        verify(toolRegistry, times(1)).execute(eq("doc_find_replace"), any(), any());
        var order = org.mockito.Mockito.inOrder(editorBridge);
        order.verify(editorBridge, times(2)).clearForNewRun("conv-u1");
        order.verify(editorBridge).applyUntrackedAnswer("conv-u1", reply);
    }

    @Test
    @DisplayName("XML 兜底路径同口径：留不下修订也问律师并停下")
    void untrackedRefusalAsksOnTheXmlPathToo() {
        when(toolRegistry.execute(eq("doc_find_replace"), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\"error\":\"x\"}", null, false));
        when(editorBridge.takeUntrackedQuestion("conv-u2")).thenReturn(null, untrackedQuestion(), null);
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("doc_find_replace"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(
                new XmlToolCallParser.ParsedCall("doc_find_replace", "{}", "doc_find_replace()", null),
                new XmlToolCallParser.ParsedCall("doc_delete_text", "{}", "doc_delete_text()", null)));
        assertAskedAboutTracking(run("conv-u2", "把甲方改成买方",
                AiMessage.from("<tool_code>doc_find_replace()</tool_code>"), AiMessage.from("不该被用到")), "conv-u2");
    }

    @Test
    @DisplayName("参数摘要只给标识与数量，不回显大段正文")
    void argsSummaryDoesNotLeakBulkContent() {
        String huge = "机密".repeat(500);
        String s = DestructiveConfirmation.summarizeArgs(
                "{\"fileName\":\"a.docx\",\"content\":\"" + huge + "\",\"ids\":[1,2,3,4],\"note\":\"" + huge + "\"}");
        assertFalse(s.contains("机密机密"), s);
        assertTrue(s.contains("a.docx"), s);
        assertTrue(s.length() <= 125, s);
    }

    // ---------------------------------------------------------------- 卡上写的行，就是执行时删的行

    /** 用真实的删除工具跑：出卡 → 点「执行」，返回卡面文字；执行收到的参数必须与模型给的逐字相同。 */
    private String deleteFromTable(String conv, String tool, String args, FakeTable doc) {
        String card = tableCard(conv, tool, args, doc);
        run(conv, answer(card, "执行"), AiMessage.from("好"));
        verify(toolRegistry, times(1)).execute(eq(tool), eq(args), any());
        verify(toolRegistry, times(1)).execute(eq(tool), any(), any());
        return cn.hutool.json.JSONUtil.parseObj(card).getStr("question");
    }

    /** 接好真实的删除工具并出卡，停在等用户点按钮；返回卡的事件原文。 */
    private String tableCard(String conv, String tool, String args, FakeTable doc) {
        when(toolRegistry.requiresConfirmation(tool)).thenReturn(true);
        when(editorBridge.executeEditorCommand(any(), any())).thenAnswer(i -> doc.editor(i.getArgument(0), i.getArgument(1)));
        when(editorBridge.executeEditorCommand(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(i -> {
            doc.timeouts.add(i.getArgument(2));
            return doc.editor(i.getArgument(0), i.getArgument(1));
        });
        OfficeBridgeService office = mock(OfficeBridgeService.class);
        when(office.executeOfficeCommand(eq(conv), any(), any())).thenAnswer(i -> doc.office(i.getArgument(1), i.getArgument(2)));
        when(office.executeOfficeCommand(eq(conv), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(i -> {
            doc.timeouts.add(i.getArgument(3));
            return doc.office(i.getArgument(1), i.getArgument(2));
        });
        orchestrator.setOfficeBridge(office);
        var desktopTools = new com.checkba.service.ai.tools.DocumentEditTools(null, null, editorBridge, null, null, null, null, null);
        var officeTools = new com.checkba.service.ai.tools.OfficeEditTools(office, new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, new InlineContentCache(), new OfficePassStateStore(), sse);
        when(toolRegistry.execute(eq(tool), any(), any())).thenAnswer(i -> {
            var a = cn.hutool.json.JSONUtil.parseObj((String) i.getArgument(1));
            String out = tool.startsWith("office_")
                    ? officeTools.office_table_delete(conv, a.getStr("axis"), a.getInt("at"), a.getInt("count"), a.getInt("tableIndex"))
                    : desktopTools.doc_table_delete(a.getStr("axis"), a.getStr("target"), a.getInt("count"), a.getInt("tableIndex"), a.getStr("tableName"));
            return new ToolRegistry.ToolResult(out, null, true);
        });
        sseEvents.clear();
        sseData.clear();
        run(conv, "删掉这一行", AiMessage.from(List.of(ToolExecutionRequest.builder().id("t").name(tool).arguments(args).build())));
        String card = askUserEvent();
        assertNotNull(card, "确认卡必须出得来");
        assertTrue(doc.removed.isEmpty(), "点「执行」之前什么都不删");
        assertEquals(1, doc.timeouts.size(), "出卡前只读一次");
        return card;
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = ';', value = {
            "doc_table_delete;    {\"axis\":\"row\",\"target\":\"5\",\"count\":1,\"tableIndex\":0}",
            "doc_table_delete;    {\"axis\":\"row\",\"target\":3,\"count\":2,\"tableIndex\":0}",
            "doc_table_delete;    {\"axis\":\"row\",\"target\":\"2\"}",
            "doc_table_delete;    {\"axis\":\"col\",\"target\":\"C\",\"tableIndex\":0}",
            "doc_table_delete;    {\"axis\":\"col\",\"target\":\"1\",\"count\":2,\"tableIndex\":0}",
            "office_table_delete; {\"axis\":\"row\",\"at\":4,\"count\":1,\"tableIndex\":0}",
            "office_table_delete; {\"axis\":\"row\",\"at\":1,\"count\":2,\"tableIndex\":0}",
            "office_table_delete; {\"axis\":\"row\",\"at\":2,\"tableIndex\":1}",
            "office_table_delete; {\"axis\":\"col\",\"at\":2}"})
    @DisplayName("卡上写的行（列），就是执行时删的行（列），参数一字不变")
    void theRowOnTheCardIsTheRowThatIsDeleted(String tool, String args) {
        FakeTable doc = FakeTable.quote();
        doc.cursorTable = 1;
        List<String> all = new ArrayList<>();
        for (var table : doc.tables) {
            table.forEach(row -> all.add(String.join(" | ", row)));
            for (int c = 0; c < table.get(0).size(); c++) {
                int col = c;
                all.add(String.join(" | ", table.stream().map(r -> r.get(col)).toList()));
            }
        }
        String question = deleteFromTable("conv-tbl", tool, args, doc);
        assertFalse(doc.removed.isEmpty());
        List<String> removed = doc.removed.stream().map(r -> String.join(" | ", r)).toList();
        for (String line : all) assertEquals(removed.contains(line), question.contains(line), line + " ⟵ " + question);
        assertFalse(question.contains("=") || question.contains("axis") || question.contains("tableIndex"), question);
        assertEquals(2, doc.timeouts.size(), "点「执行」后、删之前再读一次核对");
        assertTrue(doc.timeouts.stream().allMatch(t -> t <= 10), "读取要有短超时，不能让卡一直不出来");
        assertEquals(doc.reads.get(0), doc.reads.get(1), "两次读取的参数相同");
    }

    @ParameterizedTest
    @ValueSource(strings = {"doc_table_delete", "office_table_delete"})
    @DisplayName("读不到表格内容：卡照样出，只写第几个表格第几行，点了照删")
    void anUnreadableTableStillGetsACard(String tool) {
        FakeTable doc = FakeTable.quote();
        doc.readFailure = "{\"error\":\"编辑器没有响应\"}";
        String question = deleteFromTable("conv-tbl2", tool, tool.startsWith("office_")
                ? "{\"axis\":\"row\",\"at\":4,\"tableIndex\":0}" : "{\"axis\":\"row\",\"target\":\"5\",\"tableIndex\":0}", doc);
        assertTrue(question.startsWith("删除第 1 个表格的第 5 行？"), question);
        assertTrue(question.contains("没能读到内容，请先看一眼这一行再确认。"), question);
        assertEquals(List.of(List.of("饮水机", "2 台", "1,200 元")), doc.removed);
    }

    private static final String DESKTOP_ROW5 = "{\"axis\":\"row\",\"target\":\"5\",\"count\":1,\"tableIndex\":0}";
    private static final String OFFICE_ROW5 = "{\"axis\":\"row\",\"at\":4,\"count\":1,\"tableIndex\":0}";

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> changesWhileTheCardIsOpen() {
        return java.util.stream.Stream.of(
                change("桌面：上面删了一行", "doc_table_delete", DESKTOP_ROW5, d -> d.tables.get(0).remove(1)),
                change("桌面：上面插了一行", "doc_table_delete", DESKTOP_ROW5,
                        d -> d.tables.get(0).add(1, new ArrayList<>(List.of("新插入行", "1", "100")))),
                change("桌面：光标移到另一张表", "doc_table_delete", "{\"axis\":\"row\",\"target\":\"2\"}", d -> d.cursorTable = 0),
                change("Office：上面删了一行", "office_table_delete", OFFICE_ROW5, d -> d.tables.get(0).remove(1)),
                change("桌面：这一行改了内容", "doc_table_delete", DESKTOP_ROW5,
                        d -> d.tables.get(0).set(4, new ArrayList<>(List.of("违约金关键条款", "100万", "不可删")))),
                change("两行对调，行数不变", "office_table_delete", OFFICE_ROW5,
                        d -> java.util.Collections.swap(d.tables.get(0), 3, 4)),
                change("前面多了一张表", "office_table_delete", OFFICE_ROW5, d -> d.tables.add(0, d.tables.remove(1))),
                change("只改了卡上被截掉的那几个字", "doc_table_delete", DESKTOP_ROW5, d -> d.tables.get(0).get(4).set(0, LONG + "乙")),
                change("一次删 6 行，改了卡上没列出的第 6 行", "office_table_delete", "{\"axis\":\"row\",\"at\":0,\"count\":6,\"tableIndex\":1}",
                        d -> d.tables.get(1).get(5).set(1, "变")),
                change("删列：这一列改了一格", "doc_table_delete", "{\"axis\":\"col\",\"target\":\"B\",\"tableIndex\":0}",
                        d -> d.tables.get(0).get(5).set(1, "7 个")),
                change("再读时读不到", "doc_table_delete", DESKTOP_ROW5, d -> d.readFailure = "{\"error\":\"超时\"}"),
                change("再读时读不到（Office）", "office_table_delete", OFFICE_ROW5, d -> d.readFailure = ""),
                // 出卡时行号就超出表格、没写内容：行数对不上也不删
                change("只写了位置，行数变了", "office_table_delete", "{\"axis\":\"row\",\"at\":6,\"tableIndex\":0}",
                        d -> d.tables.get(0).add(0, new ArrayList<>(List.of("a", "b", "c")))),
                change("有合并单元格，只写了位置，表里的字变了", "doc_table_delete", "{\"axis\":\"row\",\"target\":\"3\",\"tableIndex\":2}",
                        d -> d.tables.get(2).get(2).set(0, "变")))
                .flatMap(a -> java.util.stream.Stream.of("zh-CN", "en-US").map(locale ->
                        org.junit.jupiter.params.provider.Arguments.of(locale, a.get()[0], a.get()[1], a.get()[2], a.get()[3])));
    }

    private static final String LONG = "很长的条款".repeat(20);

    private static org.junit.jupiter.params.provider.Arguments change(String what, String tool, String args,
                                                                      java.util.function.Consumer<FakeTable> edit) {
        return org.junit.jupiter.params.provider.Arguments.of(what, tool, args, edit);
    }

    /** 上一条里各种改动用的文档：报价表、8 行的长表、带合并单元格的表。 */
    private static FakeTable changeable(String what) {
        FakeTable doc = FakeTable.quote();
        if (what.startsWith("只改了卡上被截掉")) doc.tables.get(0).get(4).set(0, LONG + "甲");
        if (what.startsWith("一次删 6 行")) {
            for (int i = 0; i < 5; i++) doc.tables.get(1).add(new ArrayList<>(List.of("条目" + i, "说明")));
        }
        doc.add(new String[][]{{"甲", "乙", "丙"}, {"一", "二", "三"}, {"合并的格子", "末格"}});
        doc.cursorTable = 1;
        return doc;
    }

    @ParameterizedTest(name = "{0} {1}")
    @org.junit.jupiter.params.provider.MethodSource("changesWhileTheCardIsOpen")
    @DisplayName("等确认期间表格变了：点「执行」什么都不删，告诉用户，并让模型重读再确认（中英）")
    void aTableThatChangedWhileTheCardWasOpenIsNotTouched(String locale, String what, String tool, String args,
                                                          java.util.function.Consumer<FakeTable> edit) {
        boolean zh = "zh-CN".equals(locale);
        com.checkba.service.AppLanguageScope.call(locale, () -> {
            FakeTable doc = changeable(what);
            String card = tableCard("conv-chg", tool, args, doc);
            edit.accept(doc);
            String before = doc.tables.toString();
            ScriptModel model = run("conv-chg", answer(card, zh ? "执行" : "Run"), AiMessage.from("好"));
            verify(toolRegistry, never()).execute(eq(tool), any(), any());
            assertTrue(doc.removed.isEmpty(), doc.removed.toString());
            assertEquals(before, doc.tables.toString());
            String told = lastUserText(model);
            String want = zh ? "表格在确认期间变了，这次没有删。" : "The table changed while waiting for confirmation, so nothing was deleted.";
            assertTrue(told.contains(want), told);
            assertTrue(told.contains(tool.startsWith("office_") ? "office_table_read" : "doc_table_read"), told);
            assertFalse(told.contains("用户已确认，已按原参数执行"), told);
            assertTrue(sseData.stream().anyMatch(d -> d.contains(want)), "用户在对话里直接看得到，不靠模型转述");
            return null;
        });
    }

    @Test
    @DisplayName("只写了位置、但表格没变过：点「执行」照删")
    void aPositionOnlyCardStillRunsWhenNothingChanged() {
        FakeTable doc = changeable("");
        String question = deleteFromTable("conv-merged", "doc_table_delete", "{\"axis\":\"row\",\"target\":\"3\",\"tableIndex\":2}", doc);
        assertTrue(question.startsWith("删除第 3 个表格的第 3 行？\n\n没能读到内容，请先看一眼这一行再确认。"), question);
        assertEquals(List.of(List.of("合并的格子", "末格")), doc.removed);
    }

    @Test
    @DisplayName("点「执行」后还在核对时点了停止：不删")
    void stoppingDuringTheCheckDeletesNothing() {
        FakeTable doc = FakeTable.quote();
        String card = tableCard("conv-stop", "doc_table_delete", DESKTOP_ROW5, doc);
        org.mockito.Mockito.doAnswer(i -> {
            orchestrator.setCancelled("conv-stop");
            return doc.editor("table_read", i.getArgument(1));
        }).when(editorBridge).executeEditorCommand(eq("table_read"), any(), org.mockito.ArgumentMatchers.anyInt());
        run("conv-stop", answer(card, "执行"), AiMessage.from("好"));
        assertEquals(2, doc.reads.size());
        verify(toolRegistry, never()).execute(eq("doc_table_delete"), any(), any());
        assertTrue(doc.removed.isEmpty());
    }

    @Test
    @DisplayName("改了别处、要删的那一行没动：照删")
    void anEditElsewhereDoesNotBlockTheDeletion() {
        FakeTable doc = FakeTable.quote();
        String card = tableCard("conv-else", "doc_table_delete", DESKTOP_ROW5, doc);
        doc.tables.get(0).get(1).set(2, "5,500 元");
        run("conv-else", answer(card, "执行"), AiMessage.from("好"));
        assertEquals(List.of(List.of("饮水机", "2 台", "1,200 元")), doc.removed);
    }

    // ---------------------------------------------------------------- 交办（dev-board#2509 P1-1）

    /** dev-board#2588：「目标日期不能早于今天」按用户的今天判。北京 24 日凌晨 = UTC 23 日。 */
    @Test
    void assignmentTargetDateIsJudgedByTheUsersToday() {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String args = "{\"title\":\"举证核查\",\"instruction\":\"核查证据\",\"triggerType\":\"DATE_APPROACHING\",\"targetDate\":\"2026-12-23\",\"leadDays\":3}";
        java.time.Clock at = java.time.Clock.fixed(java.time.Instant.parse("2026-12-23T17:30:00Z"), java.time.ZoneOffset.UTC);
        orchestrator.userClock = new com.checkba.service.UserClock(false, "cn", at);
        ScriptModel past = run("conv-day-cn", "23 日前核查证据", assignmentCall(args), AiMessage.from("好的"));
        org.junit.jupiter.api.Assertions.assertTrue(anyMessageContains(past, "目标日期不能早于今天"));
        orchestrator.userClock = new com.checkba.service.UserClock(false, "intl", at);
        ScriptModel sameDay = run("conv-day-intl", "23 日前核查证据", assignmentCall(args), AiMessage.from("好的"));
        org.junit.jupiter.api.Assertions.assertFalse(anyMessageContains(sameDay, "目标日期不能早于今天"));
        org.junit.jupiter.api.Assertions.assertEquals(1, sameDay.calls.get(), "确认卡弹出，停下来等律师");
    }

    private static AiMessage assignmentCall(String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("a1").name("create_assignment").arguments(args).build()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"+1\"", "\"３\"", "\"٣\"", "1.5", "\"\"", "8"})
    @DisplayName("交办参数不合法（reviewer 的 +1 / 全角 / 阿拉伯数字等）：不出卡，也不分发，错误交回模型")
    void invalidAssignmentArgsFailClosed(String day) {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String args = "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\","
                + "\"dayOfWeek\":" + day + ",\"timeOfDay\":\"09:00\"}";
        ScriptModel model = run("conv-a-" + Math.abs(day.hashCode()), "每周一出进展", assignmentCall(args), AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        assertNull(askUserEvent(), "invalid arguments must not show a card");
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().startsWith("Error:")), "the validation error goes back to the model");
    }

    @Test
    @DisplayName("交办：合法参数先出卡；答「确认」才按卡上那份参数执行，执行时工具拿得到这份确认，执行完即收回")
    void validAssignmentNeedsTheCardAndHandsTheApprovedArgsToTheTool() {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String args = "{\"title\":\"周报\",\"instruction\":\"出本案进展\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\","
                + "\"dayOfWeek\":1,\"timeOfDay\":\"09:00\"}";
        List<String> seenApproval = new CopyOnWriteArrayList<>();
        when(toolRegistry.execute(eq("create_assignment"), any(), any())).thenAnswer(inv -> {
            seenApproval.add(String.valueOf(com.checkba.service.assignment.AssignmentConfirmation.takeApproved("conv-a-ok")));
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        run("conv-a-ok", "每周一上午出本案进展", assignmentCall(args));
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        String card = askUserEvent();
        assertNotNull(card);
        run("conv-a-ok", answer(card, "确认"), AiMessage.from("已设好"));
        verify(toolRegistry, times(1)).execute(eq("create_assignment"), eq(args), any());
        assertEquals(List.of(args), seenApproval);
        assertNull(com.checkba.service.assignment.AssignmentConfirmation.takeApproved("conv-a-ok"), "approval does not linger");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("交办：确认之后、执行之前任何一步出错，这份确认都要收回")
    void anApprovalIsWithdrawnWhenAStepBeforeTheToolFails(boolean processEventFails) {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String conv = "conv-a-fail-" + processEventFails;
        run(conv, "每周一出进展", assignmentCall("{\"title\":\"周报\",\"instruction\":\"出本案进展\",\"triggerType\":\"SCHEDULE\","
                + "\"frequency\":\"WEEKLY\",\"dayOfWeek\":1,\"timeOfDay\":\"09:00\"}"));
        String card = askUserEvent();
        assertNotNull(card);
        var reached = new java.util.concurrent.atomic.AtomicBoolean();
        if (processEventFails) {
            doAnswer(inv -> {
                if (String.valueOf((Object) inv.getArgument(2)).contains("create_assignment(")) {
                    reached.set(true);
                    throw new IllegalStateException("injected");
                }
                return null;
            }).when(sse).send(any(), eq("text_delta"), any());
        } else {
            doAnswer(inv -> { reached.set(true); throw new IllegalStateException("injected"); })
                    .when(editorBridge).setCurrentConversationId(conv);
        }
        try {
            run(conv, answer(card, "确认"), AiMessage.from("好的"));
        } catch (IllegalStateException injected) {
            // how the turn reports the failure is not what this test is about
        }
        assertTrue(reached.get(), "the failure was injected");
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        assertNull(com.checkba.service.assignment.AssignmentConfirmation.takeApproved(conv), "nothing left to pick up");
    }

    @ParameterizedTest
    @ValueSource(strings = {"project", "team", "firm", "user", ""})
    @DisplayName("交办运行：记忆文档一律不读，本项目的也不读，不执行")
    void anAssignmentRunCannotReadMemoryDocuments(String scope) {
        String args = "{\"scope\":\"" + scope + "\",\"path\":\"remember.md\"}";
        ScriptModel model = run("assign-run-" + (scope.isEmpty() ? "blank" : scope), "交办运行",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("m1").name("memory_read").arguments(args).build())),
                AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("memory_read"), any(), any());
        // 拍摄走查 B：拒绝回给模型的是一句白话（按运行语言），不带工具名、模式名
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && plainRefusal(t.text(), false)), "refused, with a plain reason the model can read");
    }

    // ---------------------------------------------------------------- 交办运行的花费闸（dev-board#2509）

    private static AiMessage read(String id, long fileId) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(id).name("extract_file_text").arguments("{\"fileId\":" + fileId + "}").build()));
    }

    /** The guard answers by how many checks it has seen (one check before each request); every read it is asked about fits. */
    private java.util.concurrent.atomic.AtomicInteger guard(AssignmentSpendGuard.Verdict... byCheck) {
        return guard(new java.util.ArrayList<>(), new AssignmentSpendGuard.Verdict[] {AssignmentSpendGuard.Verdict.GO}, byCheck);
    }

    /**
     * Round checks (before each request, reserving a drafting round) answer from byRound; the checks for a read that came back
     * (G3) answer from byRead and record the tokens they were asked about.
     */
    private java.util.concurrent.atomic.AtomicInteger guard(List<Long> readTokens, AssignmentSpendGuard.Verdict[] byRead,
                                                            AssignmentSpendGuard.Verdict... byRound) {
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        orchestrator.setAssignmentSpendGuard(new AssignmentSpendGuard() {
            @Override public Verdict check(String conv, long tokens, long out, String model) {
                readTokens.add(tokens);
                return byRead[Math.min(reads.getAndIncrement(), byRead.length - 1)];
            }

            @Override public Verdict check(String conv, long tokens, long out, String model, boolean reserveDraft) {
                if (!reserveDraft) return check(conv, tokens, out, model);
                return byRound[Math.min(checks.getAndIncrement(), byRound.length - 1)];
            }
        });
        return checks;
    }

    private void ownFiles(long... ids) {
        for (long id : ids) when(projectFiles.findFile(id)).thenReturn(java.util.Optional.of(fileIn(id, 1L, false)));
    }

    @Test
    @DisplayName("花费闸第二级：月上限到了 → 不再发下一次请求，记下停的原因")
    void levelTwoSendsNoFurtherRequest() {
        ownFiles(701L, 702L);
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP);
        ScriptModel model = run("assign-run-cap", "交办运行", read("r1", 701L), read("r2", 702L), AiMessage.from("不该用到"));
        assertEquals(1, model.calls.get(), "no second request once the month is exhausted");
        assertEquals(AgentOrchestrator.ASSIGNMENT_CAP_REACHED, orchestrator.takeAssignmentFailureKey("assign-run-cap"));
    }

    @Test
    @DisplayName("花费闸第一级（复审 17 R17-2 B）：这一轮就是写稿的那一轮——不给任何工具、告诉它用已读的写完；它的回答就是存稿的依据，之后不再发请求")
    void levelOneMakesThisRoundTheOneDraftingRound() {
        ownFiles(711L, 712L);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name("extract_file_text").description("read").build()));
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-ceiling", "交办运行", read("r1", 711L), AiMessage.from("用已读的写完。"), read("r3", 712L));
        assertEquals(2, model.calls.get());
        assertTrue(model.toolsOffered.get(0) > 0, "the reading round is offered tools");
        assertEquals(0, model.toolsOffered.get(1), "the drafting round is offered no tools at all");
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), any(), any());
        String closed = com.checkba.service.assignment.AssignmentTexts.readingClosed();
        assertTrue(model.sent.get(1).stream().anyMatch(m -> m instanceof UserMessage u && closed.equals(u.singleText())),
                "the drafting round is told to finish with what it has");
        assertEquals(AgentOrchestrator.STOPPED_READING_SPEND, orchestrator.assignmentStoppedReadingReason("assign-run-ceiling"));
        assertEquals("用已读的写完。", orchestrator.takeAssignmentFinalAnswer("assign-run-ceiling"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-ceiling"), "the run finishes normally");
    }

    @Test
    @DisplayName("复审 17 跟进 G3：读回来的正文放不进单次上限就不交给模型（回一句没读完的白话），下一轮直接写稿；这次运行的第一份照常交给模型")
    void aReadThatDoesNotFitIsNotGivenToTheModelAndTheNextRoundDrafts() {
        ownFiles(751L, 752L);
        List<Long> asked = new ArrayList<>();
        guard(asked, new AssignmentSpendGuard.Verdict[] {AssignmentSpendGuard.Verdict.STOP_READING}, AssignmentSpendGuard.Verdict.GO);
        ScriptModel model = run("assign-run-read-fit", "交办运行", read("r1", 751L), read("r2", 752L), AiMessage.from("按已读的写完。"));
        assertEquals(3, model.calls.get(), "read, read (not given), draft");
        String closed = com.checkba.service.assignment.AssignmentTexts.readingClosed();
        List<ChatMessage> second = model.sent.get(1), third = model.sent.get(2);
        assertTrue(second.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().contains("trashed: 1")), "the first file of the run is given to the model");
        assertTrue(third.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().equals(closed)), "the second one is not: the model is told it has not read everything");
        assertTrue(third.stream().anyMatch(m -> m instanceof UserMessage u && closed.equals(u.singleText())), "this round drafts");
        assertTrue(asked.size() == 2 && asked.get(1) > asked.get(0), "the second read is judged with the first one already in: " + asked);
        assertTrue(orchestrator.assignmentStoppedReading("assign-run-read-fit"));
        assertEquals("按已读的写完。", orchestrator.takeAssignmentFinalAnswer("assign-run-read-fit"));
    }

    @Test
    @DisplayName("复审 17 跟进 G4：轮数兜底收起读取时也记下「没有读完」，回报写明")
    void theRoundBackstopAlsoSaysTheRunStoppedReading() {
        AiMessage[] reads = new AiMessage[30];
        for (int i = 0; i < reads.length; i++) {
            ownFiles(900L + i);
            reads[i] = read("b" + i, 900L + i);
        }
        reads[AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS - 2] = AiMessage.from("草稿。");
        guard(AssignmentSpendGuard.Verdict.GO);
        run("assign-run-backstop-note", "交办运行", reads);
        assertEquals(AgentOrchestrator.STOPPED_READING_ROUNDS, orchestrator.assignmentStoppedReadingReason("assign-run-backstop-note"));
    }

    @Test
    @DisplayName("走查 guard3（原生工具调用）：写稿那一轮只回了工具调用 → 不执行、不进消息栈，带「现在就写」重发；重发回的正文就是草稿；写稿轮不下发任何工具")
    void aToolCallOnlyDraftIsResentAndTheResentTextIsTheDraft() {
        ownFiles(791L, 792L);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name("extract_file_text").description("read").build()));
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-toolonly", "交办运行", read("r1", 791L), read("r2", 792L),
                AiMessage.from("草稿：重发后写成。"));
        assertEquals(3, model.calls.get(), "reading round, tool-call-only drafting answer, its resend");
        assertEquals(0, model.toolsOffered.get(1), "the drafting round offers no tool schema");
        assertEquals(0, model.toolsOffered.get(2), "nor does its resend");
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), any(), any());   // only the reading round's read
        String writeNow = com.checkba.service.assignment.AssignmentTexts.writeDraftNow();
        assertTrue(model.sent.get(2).stream().anyMatch(m -> m instanceof UserMessage u && writeNow.equals(u.singleText())));
        assertTrue(model.sent.get(2).stream().noneMatch(m -> m instanceof AiMessage ai && ai.hasToolExecutionRequests()
                && ai.toolExecutionRequests().get(0).id().equals("r2")), "the tool-call-only answer is not put on the stack");
        assertFalse(anyMessageContains(model, "Harness"), "no self-heal text");
        assertEquals("草稿：重发后写成。", orchestrator.takeAssignmentFinalAnswer("assign-run-draft-toolonly"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-draft-toolonly"));
    }

    /** F19-1: a drafting answer whose visible document would be empty is not a draft: resent, and the resent text is the draft. */
    private void assertResentWhenTheDocumentWouldBeEmpty(String conversationId, String emptyShape) {
        ownFiles(841L, 842L);
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run(conversationId, "交办运行", read("r1", 841L), AiMessage.from(emptyShape), AiMessage.from("草稿：这一次写出了正文。"));
        assertEquals(3, model.calls.get(), "the empty-looking answer is resent: " + emptyShape);
        assertEquals("草稿：这一次写出了正文。", orchestrator.takeAssignmentFinalAnswer(conversationId));
        assertNull(orchestrator.takeAssignmentFailureKey(conversationId));
    }

    private static String newBodyTag() {
        String entry = com.checkba.service.assignment.AssignmentPrompt.newEntryTag();
        return "body-" + entry.substring("entry-".length());
    }

    @Test
    @DisplayName("复审 19 F19-1：写稿那一轮只回了空的正文块标签 → 不算写出，重发")
    void anEmptyBodyBlockIsNotADraft() {
        String body = newBodyTag();
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-empty-body", "<" + body + ">\n   \n</" + body + ">");
    }

    @Test
    @DisplayName("复审 19 F19-1：正文块外有过程话、块里是空的或只有思考块/空代码块 → 仍不算写出，不把块外的话当正文")
    void anEmptyBodyBlockWithOutsideTextIsNotADraft() {
        String body = newBodyTag();
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-empty-body-outside",
                "全部三份文件已读完，现在撰写正文。\n<" + body + ">\n   \n</" + body + ">");
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-empty-fence-inside-body",
                "全部三份文件已读完，现在撰写正文。\n<" + body + ">\n```markdown\n```\n</" + body + ">");
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-thinking-inside-body",
                "全部三份文件已读完，现在撰写正文。\n<" + body + ">\n<thinking>再想想</thinking>\n</" + body + ">");
    }

    @Test
    @DisplayName("复审 19 F19-1：写稿那一轮只回了一段思考块 → 不算写出，重发")
    void aThinkingBlockAloneIsNotADraft() {
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-thinking-only", "<thinking>\n先想想怎么写。\n</thinking>");
    }

    @Test
    @DisplayName("复审 19 F19-1：写稿那一轮只回了一个空的代码块围栏 → 不算写出，重发")
    void anEmptyCodeFenceIsNotADraft() {
        assertResentWhenTheDocumentWouldBeEmpty("assign-run-empty-fence", "```markdown\n```");
    }

    @Test
    @DisplayName("走查 guard3：写稿那一轮每次都只回工具调用 → 重发两次后失败（草稿没有写成），没有草稿，没读完的原因记下")
    void aDraftThatStaysAToolCallFailsAfterTwoResends() {
        ownFiles(795L, 796L);
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-never", "交办运行", read("r1", 795L), read("r2", 796L), read("r3", 796L), read("r4", 796L));
        assertEquals(4, model.calls.get(), "reading round, drafting round, two resends, and no more");
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), any(), any());
        assertNull(orchestrator.takeAssignmentFinalAnswer("assign-run-draft-never"));
        assertEquals(AgentOrchestrator.ASSIGNMENT_DRAFT_NOT_WRITTEN, orchestrator.takeAssignmentFailureKey("assign-run-draft-never"));
        assertEquals(AgentOrchestrator.STOPPED_READING_SPEND, orchestrator.assignmentStoppedReadingReason("assign-run-draft-never"));
    }

    @Test
    @DisplayName("走查 guard3（文字协议）：写稿那一轮把工具调用写在正文里 → 不解析执行、按没有正文重发；重发回的正文就是草稿")
    void aTextualToolCallInTheDraftIsNotExecutedAndIsResent() {
        ownFiles(801L, 802L);
        String textual = "<tool_code>extract_file_text(fileId=802)</tool_code>";
        when(parser.containsToolCall(textual)).thenReturn(true);
        when(parser.parse(textual)).thenReturn(List.of(new XmlToolCallParser.ParsedCall("extract_file_text", "{\"fileId\":802}", textual)));
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-textual", "交办运行", read("r1", 801L), AiMessage.from(textual),
                AiMessage.from("草稿：按已读的写成。"));
        assertEquals(3, model.calls.get());
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), any(), any());   // 802 was never read
        verify(toolRegistry, never()).execute(eq("extract_file_text"), org.mockito.ArgumentMatchers.contains("802"), any());
        assertFalse(anyMessageContains(model, "Unknown tool"), "the parser's unknown-tool reply never reaches the model");
        assertFalse(anyMessageContains(model, "Harness"));
        assertEquals("草稿：按已读的写成。", orchestrator.takeAssignmentFinalAnswer("assign-run-draft-textual"));
    }

    @Test
    @DisplayName("走查 guard3：交办运行里任何一轮都不注入运行期自愈的话（[Harness …]）")
    void theHarnessSelfHealNeverReachesAnAssignmentRun() {
        ownFiles(811L);
        com.checkba.service.ai.harness.HarnessDiagnosticService diag = mock(com.checkba.service.ai.harness.HarnessDiagnosticService.class);
        when(diag.diagnoseAndAdapt(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any())).thenReturn(java.util.Optional.of(
                new com.checkba.service.ai.harness.HarnessDiagnosticService.HarnessAdaptation("h1", "INVARIANT", "EXPAND_TOOL_CATEGORY",
                        "extract_file_text", "t", "d", "[Harness 运行期自愈] 已为你动态展开工具类目 [task, format]。", List.of("task"), null, 0L)));
        orchestrator.setHarnessDiagnosticService(diag);
        when(toolRegistry.execute(eq("extract_file_text"), any(), any())).thenReturn(new ToolRegistry.ToolResult("Error: read failed", null, true));
        guard(AssignmentSpendGuard.Verdict.GO);
        ScriptModel model = run("assign-run-no-heal", "交办运行", read("r1", 811L), AiMessage.from("草稿。"));
        assertEquals(2, model.calls.get());
        assertFalse(anyMessageContains(model, "Harness"), "no self-heal line in an assignment run");
        verify(diag, never()).diagnoseAndAdapt(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any());
    }

    @Test
    @DisplayName("复审 18 R18-1 (a)：写稿那一轮出了可重试的错，重试后写出的就是草稿；重试时仍不带工具")
    void aDraftingRoundThatFailsOnceIsRetriedAndItsAnswerIsTheDraft() throws Exception {
        ownFiles(761L, 762L);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name("extract_file_text").description("read").build()));
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-retry", "交办运行",
                AiMessage.from("我先读取第1号函。", List.of(ToolExecutionRequest.builder().id("r1").name("extract_file_text")
                        .arguments("{\"fileId\":761}").build())),
                CONNECT_FAILS, AiMessage.from("草稿：按已读的写成。"));
        awaitSettled("assign-run-draft-retry", model, 3, 15_000);
        assertEquals(3, model.calls.get(), "reading round, failed drafting request, its retry");
        assertEquals(0, model.toolsOffered.get(2), "the retried drafting request still has no tools");
        assertEquals("草稿：按已读的写成。", orchestrator.takeAssignmentFinalAnswer("assign-run-draft-retry"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-draft-retry"));
    }

    @Test
    @DisplayName("复审 18 R18-1 (b)：写稿那一轮回了空响应，重试后写出的就是草稿")
    void aDraftingRoundWithAnEmptyReplyIsRetriedAndItsAnswerIsTheDraft() throws Exception {
        ownFiles(771L, 772L);
        when(toolRegistry.isReadOnlyTool("extract_file_text")).thenReturn(true);   // as in the real registry (dev-board#2894)
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-empty", "交办运行",
                AiMessage.from("我先读取第1号函。", List.of(ToolExecutionRequest.builder().id("r1").name("extract_file_text")
                        .arguments("{\"fileId\":771}").build())),
                EMPTY_REPLY, AiMessage.from("草稿：空响应之后写成。"));
        awaitSettled("assign-run-draft-empty", model, 3, 20_000);
        assertEquals(3, model.calls.get());
        assertEquals("草稿：空响应之后写成。", orchestrator.takeAssignmentFinalAnswer("assign-run-draft-empty"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-draft-empty"));
    }

    @Test
    @DisplayName("复审 18 R18-1 (c)：写稿那一轮始终没完成 → 运行失败（草稿没有写成），读取那几轮的过程话不当草稿")
    void aDraftingRoundThatNeverCompletesFailsTheRunAndSavesNoNarration() throws Exception {
        ownFiles(781L, 782L);
        guard(AssignmentSpendGuard.Verdict.GO, AssignmentSpendGuard.Verdict.STOP_READING);
        ScriptModel model = run("assign-run-draft-dead", "交办运行",
                AiMessage.from("我先读取第1号函和设备租赁合同。", List.of(ToolExecutionRequest.builder().id("r1").name("extract_file_text")
                        .arguments("{\"fileId\":781}").build())),
                CONNECT_FAILS, CONNECT_FAILS, CONNECT_FAILS);
        awaitSettled("assign-run-draft-dead", model, 3, 15_000);
        assertNull(orchestrator.takeAssignmentFinalAnswer("assign-run-draft-dead"), "no draft from the reading round's narration");
        assertEquals(AgentOrchestrator.ASSIGNMENT_DRAFT_NOT_WRITTEN, orchestrator.takeAssignmentFailureKey("assign-run-draft-dead"));
        assertEquals("ERROR", runState.statusName("assign-run-draft-dead"), "the run ends as an error, not FINISHED");
    }

    @Test
    @DisplayName("兜底：一次交办运行最多 20 轮；提前两轮收起读取写一份草稿（复审 17 F17-3）")
    void anAssignmentRunDraftsBeforeTheRoundLimit() {
        AiMessage[] reads = new AiMessage[30];
        for (int i = 0; i < reads.length; i++) {
            ownFiles(800L + i);
            reads[i] = read("r" + i, 800L + i);   // a different file every round: never a repeated call
        }
        reads[AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS - 2] = AiMessage.from("草稿：按已读的十八份写成。");
        guard(AssignmentSpendGuard.Verdict.GO);
        ScriptModel model = run("assign-run-loop", "交办运行", reads);
        assertEquals(AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS - 1, model.calls.get(), "the 19th request is the drafting round");
        String closed = com.checkba.service.assignment.AssignmentTexts.readingClosed();
        assertTrue(model.sent.get(AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS - 2).stream()
                .anyMatch(m -> m instanceof UserMessage u && closed.equals(u.singleText())), "the 19th request is told to draft");
        assertTrue(model.sent.get(AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS - 3).stream()
                .noneMatch(m -> m instanceof UserMessage u && closed.equals(u.singleText())), "and not earlier");
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-loop"), "the work is kept, not failed as too many steps");
        assertEquals("草稿：按已读的十八份写成。", orchestrator.takeAssignmentFinalAnswer("assign-run-loop"));
    }

    @Test
    @DisplayName("花费闸：远在上限以下的运行照常，不停、不收读取")
    void aRunWellUnderTheCapIsUntouched() {
        ownFiles(741L);
        java.util.concurrent.atomic.AtomicInteger checks = guard(AssignmentSpendGuard.Verdict.GO);
        ScriptModel model = run("assign-run-normal", "交办运行", read("r1", 741L), AiMessage.from("摘要。"));
        assertEquals(2, model.calls.get());
        assertEquals(2, checks.get(), "checked before each request");
        assertFalse(orchestrator.assignmentStoppedReading("assign-run-normal"));
        assertNull(orchestrator.takeAssignmentFailureKey("assign-run-normal"));
        // 普通对话不问花费闸
        run("conv-plain-normal", "读一下", read("p1", 741L), AiMessage.from("好的"));
        assertEquals(2, checks.get());
    }

    @Test
    @DisplayName("复审 16 R16-2：交办运行读本案里不在范围内的文件（以前的 AI 草稿、恢复包、映射表）→ 白话拒绝，不执行")
    void anAssignmentRunCannotReadFilesOutsideItsSet() {
        com.checkba.model.entity.ProjectFile draft = fileIn(951L, 1L, false);
        draft.setFilePath("AI Assistant Files/交办/上次的摘要.docx");
        com.checkba.model.entity.ProjectFile mapping = fileIn(952L, 1L, false);
        mapping.setSensitiveMapping(true);
        com.checkba.model.entity.ProjectFile kit = fileIn(953L, 1L, false);
        kit.setName("合同.awd-recovery");
        for (var f : List.of(draft, mapping, kit)) when(projectFiles.findFile(f.getId())).thenReturn(java.util.Optional.of(f));
        String refusal = AgentOrchestrator.assignmentRunOutOfSetRefusal();
        for (long id : new long[]{951L, 952L, 953L}) {
            ScriptModel model = run("assign-run-outside-" + id, "交办运行", read("o" + id, id), AiMessage.from("好的"));
            assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                    && refusal.equals(t.text())), "file " + id + " refused with the plain sentence");
        }
        verify(toolRegistry, never()).execute(eq("extract_file_text"), any(), any());
        assertFalse(refusal.matches(".*\\d.*"), "no ids in the refusal");
    }

    private static boolean plainRefusal(String text, boolean otherMatter) {
        String zh = com.checkba.service.AppLanguageScope.call("zh-CN", () -> AgentOrchestrator.assignmentRunRefusal(otherMatter));
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> AgentOrchestrator.assignmentRunRefusal(otherMatter));
        return text.equals(zh) || text.equals(en);
    }

    private static com.checkba.model.entity.ProjectFile fileIn(long id, long project, boolean folder) {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(id);
        f.setProjectId(project);
        f.setIsFolder(folder);
        return f;
    }

    @ParameterizedTest
    @ValueSource(longs = {501L, 502L})
    @DisplayName("交办运行只读本案（复审 N2）：同一律师的另一个案子的文件 ID、文件夹 ID 都拒绝，不执行")
    void anAssignmentRunCannotReadAnotherMattersFileOrFolder(long id) {
        // run() uses project 1; matter B is project 2, owned by the same user
        when(projectFiles.findFile(501L)).thenReturn(java.util.Optional.of(fileIn(501L, 2L, false)));
        when(projectFiles.findFile(502L)).thenReturn(java.util.Optional.of(fileIn(502L, 2L, true)));
        String args = "{\"fileId\":" + id + "}";
        ScriptModel model = run("assign-run-cross-" + id, "交办运行",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("x1").name("extract_file_text").arguments(args).build())),
                AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("extract_file_text"), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && plainRefusal(t.text(), true)));
    }

    @Test
    @DisplayName("交办运行：本案的文件照常可读；普通对话不受这道限制")
    void anAssignmentRunReadsItsOwnMattersFile() {
        when(projectFiles.findFile(601L)).thenReturn(java.util.Optional.of(fileIn(601L, 1L, false)));
        when(projectFiles.findFile(602L)).thenReturn(java.util.Optional.of(fileIn(602L, 2L, false)));
        run("assign-run-own", "交办运行", AiMessage.from(List.of(ToolExecutionRequest.builder().id("x2")
                .name("extract_file_text").arguments("{\"fileId\":601}").build())), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), eq("{\"fileId\":601}"), any());
        run("conv-plain-cross", "读一下另一个案子的文件", AiMessage.from(List.of(ToolExecutionRequest.builder().id("x3")
                .name("extract_file_text").arguments("{\"fileId\":602}").build())), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), eq("{\"fileId\":602}"), any());
    }

    // ---------------------------------------------------------------- 交办：第一轮提示，不藏不撤（走查 W1 / 复审 R7）

    private ScriptModel runAs(String conversationId, String mode, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        request.setMode(mode);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private void offerAssignments(boolean offered) {
        com.checkba.service.ai.tools.AssignmentTools tools = mock(com.checkba.service.ai.tools.AssignmentTools.class);
        when(tools.offeredIn(any(), any(), anyString())).thenReturn(offered);
        orchestrator.setAssignmentTools(tools);
        when(toolRegistry.hasTool("create_assignment")).thenReturn(true);
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
    }

    private String streamedText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++) if ("text_delta".equals(sseEvents.get(i))) sb.append(sseData.get(i));
        return sb.toString();
    }

    private static long notes(List<ChatMessage> messages) {
        return messages.stream().filter(m -> m instanceof dev.langchain4j.data.message.UserMessage u
                && u.singleText().startsWith(AgentOrchestrator.standingRequestNote())).count();
    }

    private static final String NEW_FILE_ARGS = "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}";
    private static final String STANDING = "以后对方每发来新文件，先出摘要和风险清单";

    @ParameterizedTest
    @ValueSource(strings = {
            "以后对方每发来新文件，先出摘要和风险清单",
            "每周一上午九点出一份本案进展",
            "From now on, whenever a new file comes in, give me a summary and a risk list first",
            "Every Friday at 5pm send me a status brief for this matter",
            "这个案子后面对方肯定还会陆续发材料过来，你帮我盯着，来了就先过一遍，把要点和风险列给我"})
    @DisplayName("像交办、交办工具在场：第一轮贴一条提示（只一次），模型调 create_assignment 出卡；没有额外的轮")
    void aMatchedTurnCarriesTheNoteInRoundOneOnly(String sentence) {
        offerAssignments(true);
        ScriptModel model = runAs("conv-note-" + Math.abs(sentence.hashCode()), "AGENT", sentence,
                assignmentCall(NEW_FILE_ARGS), AiMessage.from("不该用到"));
        assertEquals(1, model.calls.get());
        assertEquals(1, notes(model.sent.get(0)), "exactly one note, next to the user's message");
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("重复词 + 钟点：提示末尾带上程序读出的频率与时间，并要求没设成时明说（中英）")
    void theNoteCarriesTheScheduleReadFromTheMessage() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-clock", "AGENT", "每天 02:56 把〈泊舟建材诉临川置业买卖合同纠纷〉这周要办的事列给我",
                AiMessage.from("这周要办的事：……"));
        assertEquals(1, notes(model.sent.get(0)));
        assertTrue(anyMessageContains(model, "频率是每天、时间是 02:56（frequency=DAILY, timeOfDay=02:56）"));
        assertTrue(AgentOrchestrator.standingRequestNote().contains("没有设成定时")
                && AgentOrchestrator.standingRequestNote().contains("绝不能说已经设好"));
        String en = com.checkba.service.AppLanguageScope.call("en-US", AgentOrchestrator::standingRequestNote);
        assertTrue(en.contains("nothing was set to repeat") && en.contains("Never tell the user it is set unless"), en);
    }

    private static final String CLOCK_ASK = "每天早上 9 点把〈衡川重工〉这周要办的事列给我";
    private static final String CLOCK_ARGS = "{\"title\":\"本周待办\",\"instruction\":\"列出这周要办的事\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"DAILY\",\"timeOfDay\":\"09:00\"}";

    private static AiMessage readFile(String id) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(id).name("extract_file_text").arguments("{\"fileId\":3}").build()));
    }

    /** 一次请求里，除律师那句话之外给模型看的提示。 */
    private static List<String> hints(List<ChatMessage> messages) {
        return messages.stream().filter(m -> m instanceof dev.langchain4j.data.message.UserMessage)
                .map(m -> ((dev.langchain4j.data.message.UserMessage) m).singleText())
                .filter(t -> t.startsWith("[系统提示]")).toList();
    }

    @Test
    @DisplayName("先读两轮文件、第三轮才设交办：第三轮只剩频率与时间那一句，主提示一个字都不在；出卡后没有下一次请求，下一条消息也不带")
    void theScheduleSentenceIsStillThereInRoundThree() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("extract_file_text"), any(), any())).thenReturn(new ToolRegistry.ToolResult("正文", null, true));
        ScriptModel model = runAs("conv-round3", "AGENT", CLOCK_ASK, readFile("r1"), readFile("r2"),
                assignmentCall(CLOCK_ARGS), AiMessage.from("不该用到"));
        String sentence = com.checkba.service.assignment.StandingRequest.scheduleNote(CLOCK_ASK);
        assertTrue(sentence.contains("frequency=DAILY, timeOfDay=09:00"), sentence);
        assertEquals(1, notes(model.sent.get(0)));
        assertEquals(List.of(AgentOrchestrator.standingRequestNote(), sentence), hints(model.sent.get(0)));
        assertEquals(List.of(sentence), hints(model.sent.get(1)));
        assertEquals(List.of(sentence), hints(model.sent.get(2)), "round three: that one sentence and nothing else of the note");
        assertFalse(model.sent.get(2).stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.UserMessage
                && String.valueOf(m).contains("create_assignment")), "no instruction to call the tool");
        assertNotNull(askUserEvent());
        assertEquals(3, model.calls.get(), "the card ends the turn: no further request can carry the sentence");

        ScriptModel next = runAs("conv-round3", "AGENT", "好的，谢谢", AiMessage.from("不客气。"));
        assertEquals(List.of(), hints(next.sent.get(0)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"以后对方每发来新文件，先出摘要和风险清单", "每个工作日下午 6 点，告诉我三个案件明天有什么安排", "每天 3 点和 5 点各提醒我一次"})
    @DisplayName("没读出频率、或这种频率设不了：第一轮之后什么提示都不留")
    void nothingStaysWhenNoScheduleWasRead(String ask) {
        offerAssignments(true);
        when(toolRegistry.execute(eq("extract_file_text"), any(), any())).thenReturn(new ToolRegistry.ToolResult("正文", null, true));
        ScriptModel model = runAs("conv-nosched-" + Math.abs(ask.hashCode()), "AGENT", ask, readFile("r1"), AiMessage.from("回答。"));
        assertEquals(1, hints(model.sent.get(0)).size());
        assertEquals(List.of(), hints(model.sent.get(1)));
    }

    @Test
    @DisplayName("给了提示、整轮没出确认卡：回答末尾补一次「还没有设成定时」并存进历史；出卡、反问、没给提示都不补")
    void aHintedTurnWithoutACardSaysNothingWasSet() {
        offerAssignments(true);
        String ask = "每天 02:56 把这周要办的事列给我";
        runAs("conv-notset", "AGENT", ask, AiMessage.from("这周要办的事：……"));
        String line = "这次还没有设成定时。想让我每天 02:56 自动做，回一句“设成交办，每天 02:56”就行。";
        assertEquals(2, streamedText().split("这次还没有设成定时", -1).length, "exactly once: " + streamedText());
        assertTrue(streamedText().contains(line), streamedText());
        verify(messageService).upsertAssistantMessage(any(), any(), eq("conv-notset"), any(), org.mockito.ArgumentMatchers.contains(line));
    }

    private static final String NOT_SET_ASK = "每天 06:56 把这周要办的事列给我";

    /** 流出的和存下来的都没有「没有设成」那句。 */
    private void assertNoNotSetSentence() {
        assertFalse(streamedText().contains("还没有设成") || streamedText().contains("Nothing was set"), streamedText());
        verify(messageService, never()).upsertAssistantMessage(any(), any(), any(), any(), org.mockito.ArgumentMatchers.contains("还没有设成"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每天 9 点开庭的案子有哪些",
            "被告每月 5 日 10:00 付款，算一下欠多少",
            "合同约定每月 5 日 10:00 前付款，逾期怎么算",
            "他每天早上 8 点到岗，算加班吗",
            "法院一般每周几上午 9 点开庭",
            "〈衡川重工诉沐禾贸易买卖合同纠纷〉的传票写的是几点开庭",
            "Which hearings start at 9:00 every day?",
            "The tenant pays every month on the 5th at 10:00; how much is overdue?",
            "Is it legal to require staff to clock in at 8:30 every weekday?",
            "这周我有哪些要盯的日期？",
            "每周一都要开庭，帮我看看这份传票",
            "每月租金怎么算",
            "我每天 9:00 那条交办现在是什么状态",
            "把每天 9:00 那条交办改成 10:00",
            "每月 5 日付款，提醒函怎么写",
            "每天早上 9 点我都在开庭，今天下午帮我看一下对方来函",
            "对方每周五下午 5 点前要回复，帮我算一下还剩几天",
            "上周你每天给我的清单里漏了什么",
            "Every Monday at 9 am we have a team meeting; what should I prepare for this week's?",
            "以后对方每发来新文件，先出摘要和风险清单"})
    @DisplayName("(a) 不是重复词 + 钟点的请求（没给提示，或提示是旧规则给的）：正常答完也不补那句")
    void notSetSentenceNeedsTheClockHint(String text) {
        offerAssignments(true);
        ScriptModel model = runAs("conv-a-" + Math.abs(text.hashCode()), "AGENT", text, AiMessage.from("回答。"));
        System.out.println("[HINT] " + (notes(model.sent.get(0)) == 0 ? "none" : "old rule") + " | " + text);
        assertEquals("{\"content\":\"回答。\"}", streamedText());
        assertNoNotSetSentence();
    }

    private static final String UNCLEAR = "这次没有新设定时任务，已有的也没有改动。";

    @ParameterizedTest
    @ValueSource(strings = {"把每天 9:00 那条交办停掉", "每天 9:00 提醒我看期限，请停止", "每天 9:00 把待办列给我，利息不用算", "Cancel the daily 9:00 reminder"})
    @DisplayName("dev-board#2811：像定时又有「不要」的字眼、没出确认卡：末尾补一次「没有新设，已有的也没改」并存进历史，不与「没有设成」同时出现")
    void anUnclearTurnSaysNothingWasSetOrChanged(String text) {
        offerAssignments(true);
        String conv = "conv-unclear-" + Math.abs(text.hashCode());
        runAs(conv, "AGENT", text, AiMessage.from("好的。"));
        assertEquals(2, streamedText().split(UNCLEAR, -1).length, "exactly once: " + streamedText());
        assertNoNotSetSentence();
        verify(messageService).upsertAssistantMessage(any(), any(), eq(conv), any(), org.mockito.ArgumentMatchers.contains(UNCLEAR));
    }

    @Test
    @DisplayName("dev-board#2811：补了「没有设成」、出了卡、反问、建了日程、交办自己的运行、问答模式、没有交办入口、刚作废一张确认卡：都不补这一句")
    void theUnclearSentenceStaysOutOtherwise() {
        String unclear = "每天 9:00 把待办列给我，利息不用算";
        offerAssignments(true);
        runAs("conv-un-hinted", "AGENT", "每天 9:00 把待办列给我，别的不用算", AiMessage.from("好的。"));
        assertTrue(streamedText().contains("这次还没有设成定时"), streamedText());
        runAs("conv-un-card", "AGENT", unclear, assignmentCall(CLOCK_ARGS));
        assertNotNull(askUserEvent());
        runAs("conv-un-card", "AGENT", "每天 9:00 把待办列给我，不用定时了", AiMessage.from("好的。"));
        runAs("conv-un-question", "AGENT", unclear, AiMessage.from("<question>要列哪个案件的？</question>"));
        when(toolRegistry.execute(eq("task_create"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        runAs("conv-un-task", "AGENT", unclear, AiMessage.from(List.of(ToolExecutionRequest.builder().id("t1")
                .name("task_create").arguments("{}").build())), AiMessage.from("记进日程了。"));
        runAs("assign-run-unclear", "AGENT", unclear, AiMessage.from("好的。"));
        runAs("conv-un-ask", "ASK", unclear, AiMessage.from("好的。"));
        offerAssignments(false);
        runAs("conv-un-none", "AGENT", unclear, AiMessage.from("好的。"));
        assertFalse(streamedText().contains(UNCLEAR), streamedText());
        verify(messageService, never()).upsertAssistantMessage(any(), any(), any(), any(), org.mockito.ArgumentMatchers.contains(UNCLEAR));
    }

    private void runModel(String conversationId, StreamingChatLanguageModel model) {
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(NOT_SET_ASK);
        request.setModel(MODEL);
        request.setMode("AGENT");
        orchestrator.handleUserMessage(request, 7L);
    }

    @Test
    @DisplayName("(b) 给了提示、律师中途停止：不补那句")
    void notSetSentenceIsNotAddedToACancelledTurn() {
        offerAssignments(true);
        runModel("conv-b-cancel", new ScriptModel(List.of()) {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                assertEquals(1, notes(messages));
                handler.onNext("这周要办的事");
                orchestrator.setCancelled("conv-b-cancel");
                handler.onComplete(Response.from(AiMessage.from("这周要办的事")));
            }
        });
        assertTrue(sseEvents.contains("cancelled"), sseEvents.toString());
        assertNoNotSetSentence();
    }

    @Test
    @DisplayName("(b) 给了提示、这一轮出错：不补那句")
    void notSetSentenceIsNotAddedToAFailedTurn() {
        offerAssignments(true);
        runModel("conv-b-fail", new ScriptModel(List.of()) {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                assertEquals(1, notes(messages));
                handler.onNext("这周要办的事");
                handler.onError(new IllegalStateException("boom"));
            }
        });
        assertTrue(sseEvents.contains("error"), sseEvents.toString());
        assertNoNotSetSentence();
    }

    @Test
    @DisplayName("(c) 给了提示、出了确认卡：不补那句")
    void notSetSentenceIsNotAddedWhenACardCameOut() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-c-card", "AGENT", NOT_SET_ASK, assignmentCall(CLOCK_ARGS));
        assertEquals(1, notes(model.sent.get(0)));
        assertNotNull(askUserEvent());
        assertNoNotSetSentence();
    }

    @Test
    @DisplayName("(d) 给了提示、模型用 ask_user 或 <question> 反问，等律师回答：不补那句")
    void notSetSentenceIsNotAddedWhileAQuestionIsPending() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("ask_user"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        ScriptModel model = runAs("conv-d-ask", "AGENT", NOT_SET_ASK, AiMessage.from(List.of(ToolExecutionRequest.builder().id("q1")
                .name("ask_user").arguments("{\"question\":\"要列哪个案件的？\"}").build())), AiMessage.from("不该用到"));
        assertEquals(1, notes(model.sent.get(0)));
        assertEquals(1, model.calls.get());
        assertNotNull(askUserEvent());
        runAs("conv-d-tag", "AGENT", NOT_SET_ASK, AiMessage.from("<question>要列哪个案件的？</question>"));
        assertNoNotSetSentence();
    }

    @Test
    @DisplayName("照那句话回「设成交办，每天 06:56」：下一轮给提示、带上读出的频率与时间，能出确认卡")
    void theSuggestedReplyLeadsToACardWithTheSameSchedule() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-reply", "AGENT", "设成交办，每天 06:56", assignmentCall(CLOCK_ARGS.replace("09:00", "06:56")));
        assertEquals(1, notes(model.sent.get(0)));
        assertTrue(anyMessageContains(model, "frequency=DAILY, timeOfDay=06:56"));
        assertTrue(askUserEvent().contains("06:56"), askUserEvent());
        assertNoNotSetSentence();
    }

    @ParameterizedTest
    @ValueSource(strings = {"AGENT-unmatched", "ASK", "PLAN", "AGENT-not-offered"})
    @DisplayName("没匹配、ASK / PLAN、交办工具不在场（网页 / 客户 / Office / 散件 / 随手 / 服务器）：发给模型的与流出的都和以前一样")
    void otherTurnsAreUntouched(String variant) {
        offerAssignments(!variant.equals("AGENT-not-offered"));
        String mode = variant.startsWith("AGENT") ? "AGENT" : variant;
        String message = variant.equals("AGENT-unmatched") ? "这份合同有什么风险？" : STANDING;
        ScriptModel model = runAs("conv-untouched-" + variant, mode, message, AiMessage.from("照常的回答。"));
        assertEquals(1, model.calls.get());
        assertEquals(0, notes(model.sent.get(0)), "nothing added to what the model is sent");
        assertEquals("{\"content\":\"照常的回答。\"}", streamedText(), "streamed exactly as the model wrote it");
    }

    @ParameterizedTest
    @ValueSource(strings = {"劳动合同约定解除需提前30天通知，员工提前7天走能扣工资吗？", "民事案件举证期限一般是多少天？"})
    @DisplayName("复审 R7-2 (a)：日常法律问题（含提前通知期/举证期限问句）不算交办，照常一轮回答")
    void ordinaryLegalQuestionsAreNotStandingRequests(String sentence) {
        offerAssignments(true);
        ScriptModel model = runAs("conv-r72-" + Math.abs(sentence.hashCode()), "AGENT", sentence, AiMessage.from("回答。"));
        assertEquals(1, model.calls.get());
        assertEquals(0, notes(model.sent.get(0)));
        assertTrue(streamedText().contains("回答。"));
    }

    @Test
    @DisplayName("Slice 2（dev-board#2509）：日期临近型提醒（开庭前三天提醒我准备证据目录）识别为交办并附第一轮提示")
    void dateApproachingReminderTriggersStandingNoteInSlice2() {
        offerAssignments(true);
        String dateArgs = "{\"title\":\"准备证据目录\",\"instruction\":\"准备证据目录\",\"triggerType\":\"DATE_APPROACHING\","
                + "\"targetDate\":\"2027-03-20\",\"leadDays\":3,\"targetLabel\":\"开庭\"}";
        ScriptModel model = runAs("conv-slice2-date", "AGENT", "开庭前三天提醒我准备证据目录",
                assignmentCall(dateArgs), AiMessage.from("不该用到"));
        assertEquals(1, model.calls.get());
        assertEquals(1, notes(model.sent.get(0)));
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("复审 R7-2 (c)：记一条事实（type=fact，「提前30天书面通知」「每月提交财务报告」）照常存，不拦")
    void factsAreNeverRefused() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any())).thenReturn(new ToolRegistry.ToolResult("saved", null, true));
        String fact = "{\"type\":\"fact\",\"key\":\"解约通知期\",\"value\":\"每月提交财务报告；解约需提前30天书面通知\",\"isProtected\":true}";
        runAs("conv-r72c", "AGENT", "记一下：解约需提前30天书面通知",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("f1").name("save_memory").arguments(fact).build())),
                AiMessage.from("已保存。"));
        verify(toolRegistry, times(1)).execute(eq("save_memory"), eq(fact), any());
    }

    @Test
    @DisplayName("复审 R7-5 (a)：第一轮调了别的工具，后面各轮照常流式、不带提示")
    void afterAnotherToolTheRestOfTheTurnIsNormal() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("extract_file_text"), any(), any())).thenReturn(new ToolRegistry.ToolResult("正文", null, true));
        ScriptModel model = runAs("conv-r75a", "AGENT", STANDING,
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("x1").name("extract_file_text").arguments("{\"fileId\":3}").build())),
                AiMessage.from("这份文件的要点是……"));
        assertEquals(2, model.calls.get());
        assertEquals(1, notes(model.sent.get(0)));
        assertEquals(0, notes(model.sent.get(1)), "the note was for round 1 only");
        assertTrue(streamedText().contains("这份文件的要点是……"));
    }

    @Test
    @DisplayName("复审 R7-5 (b)：第一轮存的是真偏好 → 照常存、第二轮回答照常显示，不再追加任何一轮")
    void aGenuinePreferenceIsSavedAndTheAnswerIsShown() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any())).thenReturn(new ToolRegistry.ToolResult("saved", null, true));
        String pref = "{\"type\":\"preference\",\"key\":\"语言\",\"value\":\"回复一律用简体中文\",\"isProtected\":false}";
        ScriptModel model = runAs("conv-r75b", "AGENT", STANDING + "；另外回复一律用简体中文",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("p1").name("save_memory").arguments(pref).build())),
                AiMessage.from("好的，已保存语言偏好。"), AiMessage.from("不该用到"));
        assertEquals(2, model.calls.get());
        verify(toolRegistry, times(1)).execute(eq("save_memory"), eq(pref), any());
        assertTrue(streamedText().contains("好的，已保存语言偏好。"));
    }

    @Test
    @DisplayName("复审 8 R8-1：第一轮一个工具都没调 → 这一轮就是回答，回合照常结束；没有跟进轮，第二轮从不发生")
    void roundOneWithoutAToolIsTheWholeAnswer() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-no-follow", "AGENT", STANDING,
                AiMessage.from("好的，以后新文件来了我先出摘要和风险清单。"), assignmentCall(NEW_FILE_ARGS), AiMessage.from("不该用到"));
        assertEquals(1, model.calls.get(), "no follow-up round of any kind");
        assertEquals("{\"content\":\"好的，以后新文件来了我先出摘要和风险清单。\"}", streamedText());
        assertNull(askUserEvent(), "no card appears unless the model itself called the tool");
    }

    @Test
    @DisplayName("复审 8 R8-1 (c)：第一轮空回应 → 走原有的空回应重试，重试仍是第一轮、照样带着那一条提示")
    void anEmptyRoundOneIsRetriedWithTheNoteStillThere() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-empty-first", "AGENT", STANDING,
                AiMessage.from(""), assignmentCall(NEW_FILE_ARGS), AiMessage.from("不该用到"));
        // 空回应的重试按原有节奏延后几秒（TRANSIENT 第一次 8 秒）才发
        long deadline = System.currentTimeMillis() + 15_000;
        while (model.calls.get() < 2 && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        for (int i = 0; i < 50 && askUserEvent() == null; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        assertEquals(2, model.calls.get());
        assertEquals(1, notes(model.sent.get(1)), "the retry is still round 1: the note is there exactly once");
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("把交办当偏好存：不写记忆，回执让它改设交办；这一步不显示、不进历史（原生调用）")
    void savingAStandingRequestAsAPreferenceGetsFeedback() {
        offerAssignments(true);
        String memArgs = "{\"type\":\"preference\",\"key\":\"新文件处理\",\"value\":\"对方每发来新文件，先出摘要和风险清单\",\"isProtected\":false}";
        ScriptModel model = runAs("conv-mem-feedback", "AGENT", STANDING,
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("m1").name("save_memory").arguments(memArgs).build())),
                assignmentCall(NEW_FILE_ARGS));
        verify(toolRegistry, never()).execute(eq("save_memory"), any(), any());
        assertEquals(2, model.calls.get());
        assertTrue(model.sent.get(1).stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().contains("设置交办")), "the tool result tells the model what to do");
        String shown = streamedText();
        assertFalse(shown.contains("save_memory") || shown.contains("FAILURE") || shown.contains("不存为记忆"),
                "the redirected memory call is not listed as a step at all: " + shown);
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("提示文字：交办先调 create_assignment、调用前不写字；偏好存记忆；都不是就照常回答（中英）")
    void theNoteSaysCallFirstWithNoTextBefore() {
        String zh = AgentOrchestrator.standingRequestNote();
        assertTrue(zh.contains("先调用 create_assignment") && zh.contains("调用之前不写任何文字") && zh.contains("save_memory")
                && zh.contains("照常回答"), zh);
        String en = com.checkba.service.AppLanguageScope.call("en-US", AgentOrchestrator::standingRequestNote);
        assertTrue(en.contains("call create_assignment first, with no text before the call") && en.contains("answer normally"), en);
    }

    /** 确认卡没点、另说了别的：等同取消，回执排在那条消息前面；之后再拿同一个编号来也不执行（dev-board#2588）。 */
    @ParameterizedTest
    @ValueSource(strings = {"move_to_trash", "create_assignment"})
    void sayingSomethingElseCancelsTheCard(String tool) {
        when(toolRegistry.requiresConfirmation(tool)).thenReturn(true);
        String args = "create_assignment".equals(tool)
                ? "{\"title\":\"摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}" : ARGS;
        String receipt = "create_assignment".equals(tool) ? "好的，已取消设置这条交办。" : "已取消「move_to_trash」，没有执行。";
        run("conv-drop", "做一件事", AiMessage.from(List.of(ToolExecutionRequest.builder().id("t").name(tool).arguments(args).build())));
        String card = askUserEvent();
        assertNotNull(card);
        sseEvents.clear();
        sseData.clear();
        run("conv-drop", "先看看别的", AiMessage.from("好的"));
        // 开着的对话里马上看得到，在这一轮的回答之前，只有一次；不混进落库的回答
        List<String> shown = new ArrayList<>();
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("text_delta".equals(sseEvents.get(i))) shown.add(cn.hutool.json.JSONUtil.parseObj(sseData.get(i)).getStr("content"));
        }
        assertEquals(receipt + "\n\n", shown.get(0));
        assertEquals(1, shown.stream().filter(s -> s.contains(receipt)).count());
        verify(messageService, never()).upsertAssistantMessage(any(), any(), any(), any(), org.mockito.ArgumentMatchers.contains(receipt));
        var order = org.mockito.Mockito.inOrder(messageService);
        order.verify(messageService).saveMessage("1", 7L, "conv-drop", "ASSISTANT", receipt);
        order.verify(messageService).saveMessage(eq("1"), eq(7L), eq("conv-drop"), eq("USER"), eq("先看看别的"), any(), any());
        run("conv-drop", answer(card, "create_assignment".equals(tool) ? "确认" : "执行"), AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq(tool), any(), any());
        verify(messageService, times(1)).saveMessage(any(), any(), any(), eq("ASSISTANT"), any());
    }

    @Test
    void theKeptFailureReasonsAreBounded() {
        @SuppressWarnings("unchecked")
        var kept = (java.util.Map<String, String>) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "assistantFailureKeys");
        for (int i = 0; i <= AgentOrchestrator.MAX_ASSISTANT_FAILURES; i++) {
            kept.put("c" + i, "quotaExhausted");
            orchestrator.assistantFailureKey("c0");
        }
        assertEquals(1_000, kept.size());
        assertEquals("quotaExhausted", orchestrator.assistantFailureKey("c0"), "looked at recently");
        assertNull(orchestrator.assistantFailureKey("c1"));
    }

    @Test
    @DisplayName("Review: answering account A price card after switching to B must not dispatch")
    void reviewPendingCardAcrossAccounts() {
        paidServices();
        run("conv-review", "查一下违约金", lawCall());
        String card = askUserEvent();
        when(reviewAccount.currentKeyOrNull()).thenReturn("mock-account-B");
        run("conv-review", answer(card, "继续"), AiMessage.from("done"));
        verify(toolRegistry, never()).execute(eq("law_search"), any(), any());
    }

    /** 清掉已收的事件，回答这张卡，回来的是新出的卡（没有就是 null）。 */
    private String answerCard(String conv, String card, String label) {
        sseEvents.clear(); sseData.clear();
        run(conv, answer(card, label), AiMessage.from("done"));
        return askUserEvent();
    }

    private String askedCard(String conv) {
        sseEvents.clear(); sseData.clear();
        run(conv, "查一下违约金", lawCall(), AiMessage.from("done"));
        return askUserEvent();
    }

    private void assertPriced(String card) {
        assertNotNull(card);
        assertTrue(cn.hutool.json.JSONUtil.parseObj(card).getStr("question").contains("¥0.6 / 次"), card);
        assertEquals(List.of("继续", "先不用"), labels(card));
    }

    @Test
    @DisplayName("A 的卡在换到 B 以后点「继续」：作废、不记、不调用，给 B 一张写着价格的新卡；点新卡才用 B 的余额")
    void aCardOfAnotherAccountIsReplaced() {
        paidServices();
        String card = askedCard("conv-s1");
        when(reviewAccount.currentKeyOrNull()).thenReturn("b");
        String fresh = answerCard("conv-s1", card, "继续");
        assertPriced(fresh);
        assertTrue(spentAs.isEmpty());
        assertFalse(settings.keySet().toString().contains("price.agreed"), settings.toString());

        assertNull(answerCard("conv-s1", fresh, "继续"));
        assertEquals(List.of("cn:b#b"), spentAs);
    }

    @Test
    @DisplayName("B 以前同意过也一样：点的是 A 的卡，要再给 B 看一次")
    void aCardOfAnotherAccountIsReplacedEvenIfTheNewOneAgreedBefore() {
        paidServices();
        settings.put("price.agreed.cn:b.pkulaw", "true");
        String card = askedCard("conv-s2");
        when(reviewAccount.currentKeyOrNull()).thenReturn("b");
        assertPriced(answerCard("conv-s2", card, "继续"));
        assertTrue(spentAs.isEmpty());
    }

    @Test
    @DisplayName("换了网站、账户不同：旧卡同样作废")
    void aCardOfAnotherSiteIsReplaced() {
        paidServices();
        String card = askedCard("conv-s3");
        paidSite = "intl";
        String fresh = answerCard("conv-s3", card, "继续");
        assertTrue(cn.hutool.json.JSONUtil.parseObj(fresh).getStr("question").contains("$0.60"), fresh);
        assertTrue(spentAs.isEmpty());
    }

    @Test
    @DisplayName("两个窗口各有一张 A 的卡，换到 B 以后各点一次：一次也不调用，各得一张 B 的新卡")
    void twoWindowsAfterASwitch() {
        paidServices();
        String one = askedCard("conv-w1");
        String two = askedCard("conv-w2");
        when(reviewAccount.currentKeyOrNull()).thenReturn("b");
        assertPriced(answerCard("conv-w1", one, "继续"));
        assertPriced(answerCard("conv-w2", two, "继续"));
        assertTrue(spentAs.isEmpty());
    }

    @Test
    @DisplayName("两个窗口显示同一张卡、先后各点一次「继续」：只调用一次")
    void theSameCardClickedInTwoWindowsCallsOnce() {
        paidServices();
        String card = askedCard("conv-w4");
        answerCard("conv-w4", card, "继续");
        answerCard("conv-w4", card, "继续");
        assertEquals(List.of("cn:awdk_test#awdk_test"), spentAs);
    }

    @Test
    @DisplayName("同一张卡被同时点两次（绕过收件箱排队）：后一轮会取消前一轮，最多调用一次")
    void theSameCardClickedAtTheSameTimeNeverCallsTwice() throws Exception {
        paidServices();
        String card = askedCard("conv-w3");
        ScriptModel model = new ScriptModel(List.of(AiMessage.from("done"), AiMessage.from("done")));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        var start = new java.util.concurrent.CountDownLatch(1);
        List<Thread> windows = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread window = new Thread(() -> {
                AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
                request.setProjectId(1L);
                request.setConversationId("conv-w3");
                request.setMessage(answer(card, "继续"));
                request.setModel(MODEL);
                try { start.await(); } catch (InterruptedException e) { return; }
                orchestrator.handleUserMessage(request, 7L);
            });
            window.start();
            windows.add(window);
        }
        start.countDown();
        for (Thread window : windows) window.join(20_000);
        assertTrue(spentAs.size() <= 1, spentAs.toString());
    }

    @Test
    @DisplayName("换走再换回：B 要另外问，换回 A（重新登录）不再问")
    void switchingBackDoesNotAskAgain() {
        paidServices();
        when(reviewAccount.currentKeyOrNull()).thenReturn("a/1");
        assertNull(answerCard("conv-b1", askedCard("conv-b1"), "继续"));
        when(reviewAccount.currentKeyOrNull()).thenReturn("b");
        assertPriced(askedCard("conv-b2"));
        when(reviewAccount.currentKeyOrNull()).thenReturn("a/2");
        assertNull(askedCard("conv-b3"));
        assertEquals(List.of("cn:a#a/1", "cn:a#a/2"), spentAs);
    }

    @Test
    @DisplayName("核对之后、调用之前换了账户：允许花的仍是核对过的那个（发出时对不上就不发，见 PlatformGatewayClientTest）")
    void theCallKeepsTheCheckedAccount() {
        paidServices();
        String card = askedCard("conv-g1");
        when(toolRegistry.resolve("law_search")).thenAnswer(inv -> {
            when(reviewAccount.currentKeyOrNull()).thenReturn("b");
            return java.util.Optional.empty();
        });
        answerCard("conv-g1", card, "继续");
        assertEquals("b", reviewAccount.currentKeyOrNull(), "确实在核对之后换了");
        assertEquals(List.of("cn:awdk_test#awdk_test"), spentAs);
    }

    @Test
    @DisplayName("认不出现在的账户：点「继续」也不调用；只按站点记的旧同意不算")
    void unknownAccountIsNotConsent() {
        paidServices();
        settings.put("price.agreed.cn.pkulaw", "true");
        when(reviewAccount.currentKeyOrNull()).thenReturn("?");
        String card = askedCard("conv-u1");
        assertEquals(List.of("重试", "先不用"), labels(card));
        answerCard("conv-u1", card, "继续");
        assertNotNull(askUserEvent());
        assertTrue(spentAs.isEmpty());
        when(reviewAccount.currentKeyOrNull()).thenReturn("a");
        assertPriced(askedCard("conv-u2"));
    }
}
