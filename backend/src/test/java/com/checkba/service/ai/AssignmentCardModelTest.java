// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.ai.tools.AssignmentTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.assignment.AssignmentConfirmCard;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 交办按确认卡上写的模型运行（dev-board#2817）：点按钮与发确认消息两条路存的模型相同，到点不再重选。
 * 国际站平台通道、模型选「智能」；编排器、确认卡、交办工具、交办服务都是真的。
 */
class AssignmentCardModelTest {

    private static final String DEEP = "moonshotai/kimi-k3";
    private static final String GROK = "x-ai/grok-4.3";
    private static final String ARGS = "{\"title\":\"摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}";
    private static final String ASK = "以后对方每发来新文件，先出摘要";
    /** 到点运行的提示：超过 1200 字，「智能」会按高档选。 */
    static final String RUN_PROMPT = "读新文件，写摘要。".repeat(200);

    final List<String> modelsUsed = new CopyOnWriteArrayList<>();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final Map<String, AgentInboxService.PendingCall> pending = new ConcurrentHashMap<>();
    private final List<AssistantAssignment> saved = new CopyOnWriteArrayList<>();
    private ChatModelFactory models;
    private AgentInboxService inbox;
    private AssignmentService assignments;
    AgentOrchestrator orchestrator;
    private AiMessage reply;
    /** 非空时按真实的模型目录判定（换站的用例）。 */
    ChatModelFactory site;
    /** 运行前的检查放行之后、改路由之前跑一下。 */
    Runnable afterGuard = () -> { };

    @BeforeEach
    void setUp() {
        models = mock(ChatModelFactory.class, i -> {
            if (site != null && "requireAssignmentModel".equals(i.getMethod().getName())) {
                boolean useDefault = site.requireAssignmentModel(i.getArgument(0));
                afterGuard.run();
                return useDefault;
            }
            return RETURNS_DEFAULTS.answer(i);
        });
        when(models.usesProviderCatalog()).thenReturn(true);
        when(models.adaptPlatformRoute(any(), anyBoolean())).thenAnswer(i -> site == null || i.getArgument(0) == null
                ? i.getArgument(0) : site.adaptPlatformRoute(i.getArgument(0), i.getArgument(1)));
        when(models.adaptPlatformRoute(any(), anyBoolean(), anyBoolean())).thenAnswer(i -> site == null || i.getArgument(0) == null
                ? i.getArgument(0) : site.adaptPlatformRoute(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(models.platformContextBudget(any(), anyInt(), anyDouble())).thenAnswer(i -> i.getArgument(1));
        when(models.effectiveModelSupportsTools(any())).thenReturn(true);
        when(models.getStreamingChatModel(any())).thenAnswer(i -> model(i.getArgument(0)));
        when(models.getStreamingChatModel(any(), any())).thenAnswer(i -> model(i.getArgument(0)));

        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(i -> {
            if ("ask_user".equals(i.getArgument(1))) events.add(String.valueOf((Object) i.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        when(messages.listByConversationId(any())).thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messages.countByConversationId(any())).thenReturn(2L);
        when(messages.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        when(messages.conversationScopeOf(startsWith("assign-run"))).thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("m"))));
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(i -> i.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(java.util.Optional.empty());

        inbox = mock(AgentInboxService.class);
        when(inbox.conversationLock(any())).thenReturn(new Object());
        doAnswer(i -> pending.put(i.getArgument(1), i.getArgument(2))).when(inbox).rememberPendingCall(any(), any(), any());
        when(inbox.takePendingCall(any(), any(), any(), any())).thenAnswer(i -> {
            String answer = i.getArgument(3);
            return pending.keySet().stream().filter(answer::contains).findFirst().map(pending::remove).orElse(null);
        });
        when(inbox.consumePendingCallByQuestionId(any(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            java.util.function.Function<AgentInboxService.PendingCall, Object> action = i.getArgument(5);
            AgentInboxService.PendingCall call = pending.remove((String) i.getArgument(3));
            return call == null ? null : action.apply(call);
        });

        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        AssignmentCost cost = mock(AssignmentCost.class);
        when(cost.accountCurrency()).thenReturn("USD");
        when(cost.defaultCapCents(any())).thenReturn(500L);
        when(cost.monthSpent(any(), any())).thenReturn(new AssignmentCost.Money(0, "USD", false, false));
        AssistantAssignmentRepository rows = mock(AssistantAssignmentRepository.class);
        when(rows.save(any())).thenAnswer(i -> { saved.add(i.getArgument(0)); return i.getArgument(0); });
        assignments = new AssignmentService(rows, mock(AssistantAssignmentRunRepository.class), members,
                mock(ProjectRepository.class), mock(ProjectFileRepository.class),
                mock(AssistantAssignmentSeenFileRepository.class), cost);

        AssignmentTools tool = new AssignmentTools(assignments, messages, sse, true);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(registry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(registry.requiresConfirmation("create_assignment")).thenReturn(true);
        when(registry.execute(eq("create_assignment"), any(), any())).thenAnswer(i -> {
            ToolContext ctx = i.getArgument(2);
            ToolContextHolder.set(ctx);
            try {
                String out = tool.create_assignment(null, null, null, null, null, null, null, null, null, null, null, null,
                        ctx.projectId(), ctx.conversationId(), ctx.userId());
                return new ToolRegistry.ToolResult(out, null, !out.startsWith("Error"));
            } finally {
                ToolContextHolder.clear();
            }
        });

        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        AiContextProperties context = new AiContextProperties();
        orchestrator = new AgentOrchestrator(models, messages, sse, mock(TokenUsageService.class), assembler,
                registry, skills, parser, mock(MemoryPipelineService.class), mock(ProjectFileService.class),
                mock(EditorBridgeService.class), mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(context, new ContextCompressor(null, null, context)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class), new OfficePassStateStore());
        orchestrator.setInboxService(inbox);
    }

    private StreamingChatLanguageModel model(String id) {
        return new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                modelsUsed.add(id);
                if (reply.text() != null) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        };
    }

    void turn(String conversation, String message, String model, String mode, AiMessage scripted) {
        reply = scripted;
        AgentChatRequest r = new AgentChatRequest();
        r.setProjectId(7L);
        r.setConversationId(conversation);
        r.setMessage(message);
        r.setModel(model);
        r.setMode(mode);
        orchestrator.handleUserMessage(r, 3L);
    }

    /** 出一张确认卡，返回卡的事件数据。 */
    private cn.hutool.json.JSONObject card(String conversation, String ask, String model) {
        return card(conversation, ask, model, ARGS);
    }

    private cn.hutool.json.JSONObject card(String conversation, String ask, String model, String args) {
        turn(conversation, ask, model, "AGENT", AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("a1").name("create_assignment").arguments(args).build())));
        assertFalse(events.isEmpty(), "the card is shown");
        return cn.hutool.json.JSONUtil.parseObj(events.get(events.size() - 1));
    }

    private AssistantAssignment confirm(String way, String conversation, String questionId, String model) {
        int before = saved.size();
        if ("button".equals(way)) {
            new AssignmentConfirmCard(assignments, inbox, null, null, null, null)
                    .decide(3L, 7L, conversation, questionId, true, model);
        } else {
            turn(conversation, "<ask_user_answer id=\"" + questionId + "\">\nQuestion: q\nSelected:\n- 确认\n</ask_user_answer>",
                    model, "AGENT", AiMessage.from("已设好"));
        }
        assertEquals(before + 1, saved.size(), way + ": one assignment is created");
        return saved.get(before);
    }

    /** 到点运行时实际请求的模型。 */
    private String runModel(String conversation, String storedModel) {
        modelsUsed.clear();
        turn(conversation, RUN_PROMPT, storedModel, "ASK", AiMessage.from("草稿"));
        assertFalse(modelsUsed.isEmpty(), "the run reached a model");
        assertEquals(1, modelsUsed.stream().distinct().count(), String.valueOf(modelsUsed));
        return modelsUsed.get(0);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"auto," + DEEP, GROK + "," + GROK})
    @DisplayName("按钮确认与消息确认存同一个模型，等于卡上的，到点运行就用它（提示超过 1200 字也不换）")
    void bothWaysStoreAndRunTheModelOnTheCard(String chosen, String expected) {
        List<String> stored = new ArrayList<>(), ran = new ArrayList<>(), onCard = new ArrayList<>();
        for (String way : List.of("button", "message")) {
            var card = card("conv-" + way, ASK, chosen);
            onCard.add(card.getStr("modelId"));
            String model = confirm(way, "conv-" + way, card.getStr("id"), chosen).getModelId();
            stored.add(model);
            ran.add(runModel("assign-run-" + way, model));
        }
        assertEquals("stored=" + List.of(expected, expected) + " ran=" + List.of(expected, expected) + " card=" + List.of(expected, expected),
                "stored=" + stored + " ran=" + ran + " card=" + onCard);
    }

    @ParameterizedTest
    @CsvSource({"button,1", "message,1", "button,300", "message,300"})
    @DisplayName("智能：出卡那句话长短不影响，卡上与存的都是高档；到点提示短也是它")
    void theLengthOfThePromptDoesNotMatter(String way, int repeats) {
        String conversation = "conv-len-" + way + repeats;
        var card = card(conversation, ASK + "。" + "背景说明。".repeat(repeats), "auto");
        assertEquals(DEEP, card.getStr("modelId"));
        String stored = confirm(way, conversation, card.getStr("id"), "auto").getModelId();
        assertEquals(DEEP, stored);
        modelsUsed.clear();
        turn("assign-run-" + conversation, "短", stored, "ASK", AiMessage.from("草稿"));
        assertEquals(List.of(DEEP), modelsUsed.stream().distinct().toList());
    }

    @ParameterizedTest
    @CsvSource({"button", "message"})
    @DisplayName("出卡之后在选择器里换了模型：仍按卡上写的存")
    void switchingTheModelAfterTheCardDoesNotChangeIt(String way) {
        var card = card("conv-switch-" + way, ASK, "auto");
        assertEquals(DEEP, confirm(way, "conv-switch-" + way, card.getStr("id"), GROK).getModelId());
    }

    @ParameterizedTest
    @CsvSource({"button,zh-CN", "message,zh-CN", "button,en-US", "message,en-US"})
    @DisplayName("定时、日期临近的交办与英文卡走同一条规则；同一对话再出一张卡，按新卡写的存")
    void everyTriggerAndLanguageFollowsTheSameRule(String way, String locale) {
        com.checkba.service.AppLanguageScope.run(locale, () -> {
            String conversation = "conv-kinds-" + way + locale;
            var weekly = card(conversation, ASK, "auto", "{\"title\":\"周报\",\"instruction\":\"出进展\",\"triggerType\":\"SCHEDULE\","
                    + "\"frequency\":\"WEEKLY\",\"dayOfWeek\":1,\"timeOfDay\":\"09:00\"}");
            assertEquals(DEEP, confirm(way, conversation, weekly.getStr("id"), "auto").getModelId());
            var dated = card(conversation, ASK, GROK, "{\"title\":\"备料\",\"instruction\":\"备好清单\",\"triggerType\":\"DATE_APPROACHING\","
                    + "\"targetDate\":\"2099-01-15\",\"leadDays\":3}");
            assertEquals(GROK, dated.getStr("modelId"));
            assertEquals(GROK, confirm(way, conversation, dated.getStr("id"), "auto").getModelId());
        });
    }

    @Test
    @DisplayName("卡上与交办行的名字都来自模型目录；auto 与空没有名字")
    void theCardAndTheRowShowTheCatalogueName() {
        when(models.knownModelName(DEEP)).thenReturn("MoonshotAI: Kimi K3");
        assignments.setModels(models);
        var card = card("conv-name", ASK, "auto");
        assertEquals("MoonshotAI: Kimi K3", card.getStr("modelName"));
        AssistantAssignment a = confirm("button", "conv-name", card.getStr("id"), "auto");
        assertEquals(DEEP, assignments.assignmentView(a).get("modelId"));
        assertEquals("MoonshotAI: Kimi K3", assignments.assignmentView(a).get("modelName"));
        a.setModelId("auto");
        assertNull(assignments.assignmentView(a).get("modelName"));
        a.setModelId(null);
        assertNull(assignments.assignmentView(a).get("modelName"));
        a.setModelId("vendor/unknown");
        assertEquals("vendor/unknown", assignments.assignmentView(a).get("modelName"));
    }

    @Test
    @DisplayName("升级前出的卡没写模型：照旧用确认时传来的")
    void aCardFromBeforeTheUpgradeKeepsTheOldBehaviour() {
        pending.put("ask-old", new AgentInboxService.PendingCall("create_assignment", ARGS));
        assertEquals("auto", confirm("button", "conv-old", "ask-old", "auto").getModelId());
    }

    @Test
    @DisplayName("存量 auto 交办：到点仍按智能路由（长提示进高档），行为不变")
    void existingAutoAssignmentsStillRouteAtRunTime() {
        assertEquals(DEEP, runModel("assign-run-legacy", "auto"));
    }

    @ParameterizedTest(name = "stored {0}, now domestic={1}")
    @CsvSource({"qwen3.8-max,false", DEEP + ",true"})
    @DisplayName("换站后的交办，两个方向一样：不发请求、不换模型，记「模型已不可用」（引擎据此暂停）")
    void anAssignmentFromTheOtherSiteStopsInBothDirections(String stored, boolean domestic) {
        AssignmentModelNameTest real = new AssignmentModelNameTest();
        real.setUp();
        real.domestic = domestic;
        real.stored.put(com.checkba.service.assignment.AssignmentModelUpgrade.DONE_KEY, "done");
        site = real.models;
        turn("assign-run-moved", RUN_PROMPT, stored, "ASK", AiMessage.from("草稿"));
        assertEquals(List.of(), modelsUsed);
        assertEquals(AgentOrchestrator.ASSIGNMENT_MODEL_GONE, orchestrator.takeAssignmentFailureKey("assign-run-moved"));

        if (domestic) {   // 存量 auto 与普通对话照旧
            assertEquals("qwen3.8-max", runModel("assign-run-moved-auto", "auto"));
            modelsUsed.clear();
            turn("conv-moved", "你好", stored, "ASK", AiMessage.from("好"));
            assertEquals(List.of("qwen3.8-flash"), modelsUsed);
        }
    }

    @Test
    @DisplayName("存的模型目录里没有了：不发模型请求、不换模型，记「模型已不可用」")
    void aModelThatIsGoneStopsTheRunWithoutSwitching() {
        when(models.adaptPlatformRoute(any(), anyBoolean(), eq(true))).thenThrow(new AccountException(AccountException.Kind.CONFLICT,
                "所选模型已不可用", PlatformModelCatalog.MODEL_UNAVAILABLE_REASON));
        turn("assign-run-gone", RUN_PROMPT, GROK, "ASK", AiMessage.from("草稿"));
        assertEquals(List.of(), modelsUsed);
        assertEquals(AgentOrchestrator.ASSIGNMENT_MODEL_GONE, orchestrator.takeAssignmentFailureKey("assign-run-gone"));
    }
}
