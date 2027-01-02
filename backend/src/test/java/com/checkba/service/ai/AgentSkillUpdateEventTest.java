// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.ai.AgentMode;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SSE {@code skill_update}：本轮生效的 skill 清单必须推给前端，用户才看得见
 * "这轮加载了哪些技能"（自动命中的那枚在面板里会闪一下）。
 *
 * <p>守三件事：
 * ① 每轮必发、空也发——漏发一次上一轮的 chip 就会一直挂着，用户以为它还生效着；
 * ② 请求里的 skillIds 原样传给 SkillRouter（手动选择是无状态的，后端不持久化）；
 * ③ ASK 模式下下发空列表且不带手动选择——该模式不传工具也不注入 skill 指引，
 *    面板亮着而实际没生效正是本次要消灭的"显示与实际不一致"。
 */
class AgentSkillUpdateEventTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    private ChatModelFactory chatModelFactory;
    private SkillRouter skillRouter;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private ToolRegistry toolRegistry;

    /** 一轮就收尾的假模型 */
    private static final class OneShotModel implements StreamingChatLanguageModel {
        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            AiMessage msg = AiMessage.from("<final>好的。</final>");
            handler.onNext(msg.text());
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }
    }

    private static SkillDefinition skill(String id, String name) {
        SkillDefinition def = new SkillDefinition();
        def.setId(id);
        def.setName(name);
        return def;
    }

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(new OneShotModel());

        sseEvents = new CopyOnWriteArrayList<>();
        sseData = new CopyOnWriteArrayList<>();
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("帮我出一张诉讼时间轴"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());

        skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiContextProperties contextProperties = new AiContextProperties();
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private void run(String conversationId, AgentMode mode, List<String> skillIds) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("帮我出一张诉讼时间轴");
        request.setModel(MODEL);
        request.setMode(mode.name());
        request.setSkillIds(skillIds);
        orchestrator.handleUserMessage(request, 7L);
    }

    private String skillUpdateData() {
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("skill_update".equals(sseEvents.get(i))) return sseData.get(i);
        }
        return null;
    }

    @Test
    @DisplayName("生效的 skill 随 skill_update 下发：id / name / source 三个字段是跨端契约")
    void emitsActiveSkillsWithSource() {
        // runId 由编排器现签（UUID），桩不能再按 conversationId 匹配
        SkillDefinition builtin = skill("contract-review", "合同审查");
        builtin.setBuiltinWorkflow(true);
        when(skillRouter.activeSkills(anyString())).thenReturn(List.of(
                new SkillRouter.ActiveSkill(skill("litigation-visual", "诉讼可视化"),
                        "诉讼可视化", SkillRouter.SOURCE_MANUAL),
                new SkillRouter.ActiveSkill(builtin,
                        "合同审查", SkillRouter.SOURCE_AUTO)));

        run("conv-skill", AgentMode.AGENT, List.of("litigation-visual"));

        String data = skillUpdateData();
        assertNotNull(data, "每轮都必须发 skill_update：" + sseEvents);
        assertTrue(data.contains("\"id\":\"litigation-visual\""), data);
        assertTrue(data.contains("\"source\":\"manual\""), data);
        assertTrue(data.contains("\"name\":\"合同审查\""), data);
        assertTrue(data.contains("\"source\":\"auto\""), data);
        assertTrue(data.contains("\"builtinWorkflow\":true"), data);
    }

    @Test
    @DisplayName("skillIds 原样传给 SkillRouter（手动选择无状态，每次请求携带）")
    void forwardsSkillIdsToRouter() {
        run("conv-fwd", AgentMode.AGENT, List.of("a", "b"));

        // 第二个实参是本轮的 runId（编排器现签的 UUID），只断言它非空
        verify(skillRouter).activateForTurn(eq("conv-fwd"), anyString(), eq("帮我出一张诉讼时间轴"),
                isNull(), eq(List.of("a", "b")));
    }

    @Test
    @DisplayName("一个都不生效时也发空列表——不发的话上一轮的 chip 会一直挂着")
    void emitsEmptyListWhenNothingActive() {
        run("conv-none", AgentMode.AGENT, null);

        assertEquals("{\"skills\":[]}", skillUpdateData());
    }

    @Test
    @DisplayName("ASK 模式：手动选择不参与，skill_update 下发空列表")
    void askModeDropsManualSelection() {
        when(skillRouter.activeSkills(anyString())).thenReturn(List.of(
                new SkillRouter.ActiveSkill(skill("litigation-visual", "诉讼可视化"),
                        "诉讼可视化", SkillRouter.SOURCE_MANUAL)));

        run("conv-ask", AgentMode.ASK, List.of("litigation-visual"));

        verify(skillRouter).activateForTurn(eq("conv-ask"), anyString(),
                eq("帮我出一张诉讼时间轴"), isNull(), isNull());
        assertEquals("{\"skills\":[]}", skillUpdateData(),
                "ASK 下 skill 本来就不生效，面板不该亮着 chip");
    }

    @Test
    @DisplayName("ASK 只暴露并执行 memory_list/read/search，读完后可继续生成答案")
    void askModeKeepsOnlyReadOnlyMemoryTools() {
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                spec("memory_list"), spec("memory_read"), spec("memory_search"), spec("memory_write")));
        when(toolRegistry.execute(eq("memory_read"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("remembered preference", null, true));
        List<List<String>> offered = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                           StreamingResponseHandler<AiMessage> handler) {
                offered.add(tools.stream().map(ToolSpecification::name).toList());
                AiMessage reply = calls.getAndIncrement() == 0
                        ? AiMessage.from(ToolExecutionRequest.builder().id("r1").name("memory_read")
                                .arguments("{\"path\":\"remember.md\"}").build())
                        : AiMessage.from("answer from memory");
                if (reply.text() != null) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        run("conv-ask-memory", AgentMode.ASK, null);

        assertEquals(2, offered.size(), "ASK must continue after its read tool to answer");
        assertEquals(List.of("memory_list", "memory_read", "memory_search"), offered.get(0));
        verify(toolRegistry).execute(eq("memory_read"), any(), any());
        verify(toolRegistry, never()).execute(eq("memory_write"), any(), any());
    }

    @Test
    @DisplayName("ASK 对模型伪造的 memory_write 做分发层拒绝")
    void askModeRejectsUnadvertisedWriteCall() {
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(spec("memory_read"), spec("memory_write")));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                           StreamingResponseHandler<AiMessage> handler) {
                AiMessage reply = calls.getAndIncrement() == 0
                        ? AiMessage.from(ToolExecutionRequest.builder().id("w1").name("memory_write")
                                .arguments("{}").build())
                        : AiMessage.from("write refused");
                if (reply.text() != null) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        run("conv-ask-deny", AgentMode.ASK, null);

        verify(toolRegistry, never()).execute(eq("memory_write"), any(), any());
        assertEquals(2, calls.get());
    }

    @Test
    @DisplayName("ASK 原生与XML均可执行只读版本检查")
    void askAllowsReadOnlyVersionInspection() {
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "xmlToolCallParser", new XmlToolCallParser(toolRegistry));
        List<String> reads = List.of("version_status", "version_history", "version_changes");
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(java.util.stream.Stream.concat(
                reads.stream(), java.util.stream.Stream.of("version_commit", "version_pull", "version_restore"))
                .map(AgentSkillUpdateEventTest::spec).toList());
        for (boolean xml : List.of(false, true)) {
            for (String tool : reads) {
                when(toolRegistry.hasTool(tool)).thenReturn(true);
                when(toolRegistry.execute(eq(tool), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\"changes\":[]}", null, true));
                java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
                    @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) { generate(messages, List.of(), handler); }
                    @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                        assertEquals(reads, tools.stream().map(ToolSpecification::name).toList());
                        AiMessage reply = calls.getAndIncrement() == 0
                                ? (xml ? AiMessage.from("<tool_code>" + tool + "()</tool_code>")
                                : AiMessage.from(ToolExecutionRequest.builder().id("read1").name(tool).arguments("{}").build()))
                                : AiMessage.from("<final>inspection complete</final>");
                        if (reply.text() != null) handler.onNext(reply.text());
                        handler.onComplete(Response.from(reply));
                    }
                };
                when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
                run("ask-read-" + tool + xml, AgentMode.ASK, null);
                assertEquals(2, calls.get());
            }
        }
        for (String tool : reads) verify(toolRegistry, times(2)).execute(eq(tool), any(), any());
        for (String tool : List.of("version_commit", "version_pull", "version_restore")) verify(toolRegistry, never()).execute(eq(tool), any(), any());
    }

    @Test
    @DisplayName("ASK 同时拒绝原生与 XML 版本写工具")
    void askRejectsNativeAndXmlVersionWrites() {
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "xmlToolCallParser",
                new XmlToolCallParser(toolRegistry));
        for (boolean xml : List.of(false, true)) {
            for (String tool : List.of("version_commit", "version_pull", "version_restore")) {
                when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(spec(tool)));
                when(toolRegistry.hasTool(tool)).thenReturn(true);
                java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
                    @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                        generate(messages, List.of(), handler);
                    }
                    @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                                   StreamingResponseHandler<AiMessage> handler) {
                        assertFalse(tools.stream().anyMatch(s -> s.name().equals(tool)));
                        AiMessage reply = calls.getAndIncrement() == 0
                                ? (xml ? AiMessage.from("<tool_code>" + tool + "()</tool_code>")
                                : AiMessage.from(ToolExecutionRequest.builder().id("v1").name(tool).arguments("{}").build()))
                                : AiMessage.from("<final>write refused</final>");
                        if (reply.text() != null) handler.onNext(reply.text());
                        handler.onComplete(Response.from(reply));
                    }
                };
                when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
                run("conv-ask-" + tool + xml, AgentMode.ASK, null);
                verify(toolRegistry, never()).execute(eq(tool), any(), any());
                assertEquals(2, calls.get(), "The attempted write must be rejected and followed by a reply");
            }
        }
    }

    @Test
    @DisplayName("技能裁剪不能隐藏 Agent/Plan 的六个 memory 工具")
    void skillNarrowingRetainsAllOrdinaryMemoryTools() {
        ToolSpecification action = spec("skill_action");
        List<ToolSpecification> memory = List.of("memory_list", "memory_read", "memory_search",
                "memory_write", "memory_edit", "memory_delete").stream().map(AgentSkillUpdateEventTest::spec).toList();
        List<ToolSpecification> registered = new ArrayList<>();
        registered.add(action);
        registered.addAll(memory);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(registered);
        when(skillRouter.visibleTools(any(), any())).thenReturn(List.of(action));
        List<String> offered = new CopyOnWriteArrayList<>();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                           StreamingResponseHandler<AiMessage> handler) {
                offered.addAll(tools.stream().map(ToolSpecification::name).toList());
                AiMessage reply = AiMessage.from("done");
                handler.onNext("done");
                handler.onComplete(Response.from(reply));
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        run("conv-skill-memory", AgentMode.AGENT, null);

        assertTrue(offered.contains("skill_action"));
        assertTrue(offered.containsAll(memory.stream().map(ToolSpecification::name).toList()));
    }

    @Test
    @DisplayName("运行期不可用的工具不下发给模型，同轮次内保持一致（dev-board#750）")
    void runtimeUnusableToolsNeverReachTheModel() {
        List<ToolSpecification> registered = List.of(
                spec("law_search"), spec("search_web"), spec("read_document"), spec("browse_url"));
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(registered);
        when(toolRegistry.unusableToolNames())
                .thenReturn(java.util.Set.of("law_search", "search_web"));
        when(skillRouter.visibleTools(any(), any()))
                .thenAnswer(inv -> inv.getArgument(1, List.class));
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("文档正文……", null, true));

        List<List<String>> offered = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                                           StreamingResponseHandler<AiMessage> handler) {
                offered.add(tools.stream().map(ToolSpecification::name).toList());
                // 第一轮调一个工具，逼出第二轮——本轮工具集必须一模一样
                AiMessage reply = calls.getAndIncrement() == 0
                        ? AiMessage.from(ToolExecutionRequest.builder().id("r1").name("read_document")
                                .arguments("{}").build())
                        : AiMessage.from("done");
                if (reply.text() != null) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        run("conv-runtime-gate", AgentMode.AGENT, null);

        assertEquals(2, offered.size(), "应当跑了两轮：" + offered);
        for (List<String> round : offered) {
            assertFalse(round.contains("law_search"), "没连账户时 law_search 不许下发：" + round);
            assertFalse(round.contains("search_web"), "没连账户时 search_web 不许下发：" + round);
            assertTrue(round.contains("read_document"), "本地工具绝不能连坐：" + round);
            assertTrue(round.contains("browse_url"), "本地工具绝不能连坐：" + round);
        }
        assertEquals(offered.get(0), offered.get(1), "一轮内工具集必须不变，否则通道直接 400");
        // 每轮起跑只算一次，不是每个 LLM 往返都重算
        verify(toolRegistry, times(1)).unusableToolNames();
    }

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
    }

    @Test
    @DisplayName("智能模式（auto）：按轮确定性路由模型与思考强度，并推送 SSE model_routed 事件")
    void autoModelEmitsModelRoutedEventAndUsesRoutedModelAndEffort() {
        NetworkRegionService network = mock(NetworkRegionService.class);
        when(network.effectiveRegion()).thenReturn(AllowedModels.Region.GLOBAL);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "networkRegionService", network);
        when(skillRouter.activeSkills(anyString())).thenReturn(List.of(
                new SkillRouter.ActiveSkill(skill("legal-opinion-review", "法律意见书审查"),
                        "法律意见书审查", SkillRouter.SOURCE_AUTO)));
        when(chatModelFactory.getStreamingChatModel("anthropic/claude-sonnet-5", "medium"))
                .thenReturn(new OneShotModel());

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-auto-route");
        request.setMessage("对这份法律意见书做全面实质审查");
        request.setModel("auto");
        request.setMode(AgentMode.AGENT.name());
        orchestrator.handleUserMessage(request, 7L);

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel("anthropic/claude-sonnet-5", "medium");
        verify(network, never()).effectiveRegion(); // Model routing no longer depends on the user network.
        String routedPayload = null;
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("model_routed".equals(sseEvents.get(i))) {
                routedPayload = sseData.get(i);
                break;
            }
        }
        assertNotNull(routedPayload, "智能模式必须推送 model_routed 事件：" + sseEvents);
        assertTrue(routedPayload.contains("\"requestedModel\":\"auto\""), routedPayload);
        assertTrue(routedPayload.contains("\"effectiveModel\":\"anthropic/claude-sonnet-5\""), routedPayload);
        assertTrue(routedPayload.contains("\"effectiveModelName\":\"Claude Sonnet 5\""), routedPayload);
        assertTrue(routedPayload.contains("\"tier\":\"DEEP\""), routedPayload);
    }
    @Test
    @DisplayName("国际站平台 AI：账户只能用开放权重模型，智能模式简单问答走 DeepSeek V4 Pro")
    void internationalPlatformAutoDefaultsToDeepSeekV4Pro() {
        when(chatModelFactory.usesProviderCatalog()).thenReturn(true);
        when(chatModelFactory.isDomesticPlatform()).thenReturn(false);
        when(chatModelFactory.adaptPlatformRoute(any(), anyBoolean())).thenAnswer(inv -> inv.getArgument(0));
        when(chatModelFactory.getStreamingChatModel(eq("deepseek/deepseek-v4-pro"), any()))
                .thenReturn(new OneShotModel());

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-auto-intl");
        request.setMessage("Hi, what does force majeure mean?");
        request.setModel("auto");
        request.setMode(AgentMode.ASK.name());
        orchestrator.handleUserMessage(request, 7L);

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel(eq("deepseek/deepseek-v4-pro"), any());
    }

    @Test
    @DisplayName("点名的模型被官网名单去掉（dev-board#2286）：正文先说换成了哪个；没被换、交办运行都不说")
    void aReplacedPickIsAnnouncedInTheAnswer() {
        when(chatModelFactory.usesProviderCatalog()).thenReturn(true);
        when(chatModelFactory.adaptPlatformRoute(any(), anyBoolean())).thenAnswer(inv -> new SmartModelRouter.RouteDecision(
                "x/gone", "deepseek/deepseek-v4-pro", "DeepSeek V4 Pro", SmartModelRouter.Tier.BALANCED, "medium", false));
        when(chatModelFactory.knownModelName("deepseek/deepseek-v4-pro")).thenReturn("DeepSeek V4 Pro");
        when(chatModelFactory.getStreamingChatModel(eq("deepseek/deepseek-v4-pro"), any())).thenReturn(new OneShotModel());
        for (boolean replaced : new boolean[]{true, false}) {
            when(chatModelFactory.pickReplaced("x/gone")).thenReturn(replaced);
            sseData.clear();
            AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
            request.setProjectId(1L);
            request.setConversationId("conv-replaced-" + replaced);
            request.setMessage("Hi, what does force majeure mean?");
            request.setModel("x/gone");
            request.setMode(AgentMode.ASK.name());
            orchestrator.handleUserMessage(request, 7L);
            String said = String.join("\n", sseData);
            assertEquals(replaced, said.contains("DeepSeek V4 Pro") && said.contains("> "), said);
        }
    }

    @Test
    @DisplayName("境内站平台 AI：智能模式不改成 Claude（dev-board#1951）")
    void domesticPlatformAutoKeepsRoutingRules() {
        when(chatModelFactory.usesProviderCatalog()).thenReturn(true);
        when(chatModelFactory.isDomesticPlatform()).thenReturn(true);
        when(chatModelFactory.adaptPlatformRoute(any(), anyBoolean())).thenAnswer(inv -> inv.getArgument(0));
        when(chatModelFactory.getStreamingChatModel("deepseek/deepseek-v4-flash", "low"))
                .thenReturn(new OneShotModel());

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-auto-cn");
        request.setMessage("Hi, what does force majeure mean?");
        request.setModel("auto");
        request.setMode(AgentMode.ASK.name());
        orchestrator.handleUserMessage(request, 7L);

        verify(chatModelFactory, org.mockito.Mockito.atLeastOnce()).getStreamingChatModel("deepseek/deepseek-v4-flash", "low");
        verify(chatModelFactory, org.mockito.Mockito.never()).getStreamingChatModel(eq("anthropic/claude-sonnet-5.5"), anyString());
    }
}
