// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Review counterexamples: text already shown to the user is saved once, in order, and stays in state_recovery content.
 */
class AgentOrchestratorReviewCounterexampleTest {
    private static final String CONV = "conv-pr3031-r2-ce";
    private static final String MODEL = "qwen/qwen3.7-flash";

    private final Map<String, AgentInboxItem> rows = new ConcurrentHashMap<>();
    private final List<String> sseEvents = new CopyOnWriteArrayList<>();
    private final List<String> savedContents = new CopyOnWriteArrayList<>();
    private AgentInboxService inbox;
    private AgentOrchestrator orchestrator;
    private ChatModelFactory modelFactory;
    private ToolRegistry tools;
    private ProjectAiMessageService messageService;
    private TokenUsageService tokenUsageService;
    private XmlToolCallParser xml;

    @BeforeEach
    void setUp() {
        rows.clear();
        sseEvents.clear();
        savedContents.clear();
        AgentInboxItemRepository repo = inMemoryRepository();
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1, String.class) + ":" + inv.getArgument(2));
            return null;
        }).when(sse).send(any(), any(), any());
        AgentRunStateService runState = mock(AgentRunStateService.class);
        inbox = new AgentInboxService(repo, sse, runState);

        modelFactory = mock(ChatModelFactory.class);
        when(modelFactory.decisionAssistAvailable()).thenReturn(true);

        messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        AtomicInteger assistantIds = new AtomicInteger();
        doAnswer(inv -> {
            savedContents.add(inv.getArgument(4, String.class));
            return inv.getArgument(3) != null ? inv.getArgument(3) : (long) assistantIds.incrementAndGet();
        }).when(messageService).upsertAssistantMessage(any(), any(), any(), any(), any());
        doAnswer(inv -> {
            savedContents.add(inv.getArgument(4, String.class));
            return inv.getArgument(3) != null ? inv.getArgument(3) : (long) assistantIds.incrementAndGet();
        }).when(messageService).upsertAssistantMessage(any(), any(), any(), any(), any(), any());
        doAnswer(inv -> {
            savedContents.add(inv.getArgument(4, String.class));
            return inv.getArgument(3) != null ? inv.getArgument(3) : (long) assistantIds.incrementAndGet();
        }).when(messageService).upsertAssistantMessage(any(), any(), any(), any(), any(), any(), any());
        doAnswer(inv -> {
            savedContents.add(inv.getArgument(4, String.class));
            return inv.getArgument(3) != null ? inv.getArgument(3) : (long) assistantIds.incrementAndGet();
        }).when(messageService).upsertAssistantMessage(any(), any(), any(), any(), any(), any(), any(), any());

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        doAnswer(inv -> {
            String prompt = inv.getArgument(2);
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"),
                    UserMessage.from(prompt == null ? "original" : prompt)));
        }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        tools = mock(ToolRegistry.class);
        when(tools.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(tools.resolve(anyString())).thenReturn(Optional.empty());
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(Optional.empty());

        xml = mock(XmlToolCallParser.class);
        when(xml.containsToolCall(any())).thenReturn(false);

        com.checkba.service.ProjectMemberService members = mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasReadPermission(42L, 7L)).thenReturn(true);

        tokenUsageService = mock(TokenUsageService.class);
        AiContextProperties props = new AiContextProperties();
        orchestrator = new AgentOrchestrator(
                modelFactory, messageService, sse, tokenUsageService, assembler,
                tools, skills, xml, mock(MemoryPipelineService.class), mock(ProjectFileService.class),
                mock(EditorBridgeService.class), mock(ConversationFileChangeService.class),
                mock(TodoListService.class), mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(props, new ContextCompressor(null, null, props)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new OfficePassStateStore());
        orchestrator.setInboxService(inbox);
        orchestrator.setFileAccess(mock(com.checkba.service.ProjectFileAccessService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "projectMemberService", members);
    }

    /** figuresReminder after tool round then empty final. */
    @Test
    void ce1_figuresReminderAfterToolRoundThenEmptyLastRoundKeepsStreamedText() {
        String round2Shown = "经初步核查，张三未持有甲公司股权（持股比例 0%）。";
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        runTurn("ce1", "查询甲公司的股权穿透情况，张三是否持有甲公司股权？",
                scripted(AiMessage.from(List.of(tool("read_file", "r1"))), AiMessage.from(round2Shown), empty));
        String finalSaved = savedContents.get(savedContents.size() - 1);
        assertTrue(finalSaved.contains(round2Shown), "Must keep round2Shown: " + finalSaved);
        assertTrue(finalSaved.indexOf("<process") < finalSaved.indexOf(round2Shown));
    }

    /** claimNudge -> native tool round with lead text -> empty final. */
    @Test
    void ce2_claimNudgeThenNativeToolWithTextThenEmptyLastRoundPreservesOrder() {
        String round1 = "已新建文件《催款函》。";
        String round2 = "抱歉，刚才尚未落盘，现在为您实际创建文件。";
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        runTurn("ce2", "新建一份催款函文件",
                scripted(AiMessage.from(round1), AiMessage.from(round2, List.of(tool("create_file", "c1"))), empty));
        String finalSaved = savedContents.get(savedContents.size() - 1);
        assertEquals(1, countOccurrences(finalSaved, round1), "round1 once: " + finalSaved);
        assertEquals(1, countOccurrences(finalSaved, round2), "round2 once: " + finalSaved);
        assertTrue(finalSaved.indexOf(round1) < finalSaved.indexOf(round2)
                && finalSaved.indexOf(round2) < finalSaved.indexOf("<process"),
                "Order must be round1 < round2 < process: " + finalSaved);
    }

    /**
     * Native tool round with lead text + ask_user: the lead text is saved once.
     */
    @Test
    void ce7_nativeAskUserWithLeadTextMustNotDuplicateLeadText() {
        String lead = "在起草前，我先向您确认两个关键前提：";
        String askArgs = "{\"question\":\"违约金按日万分之三还是千分之五计算？\",\"options\":[\"日万分之三\",\"日千分之五\"]}";
        runTurn("ce7", "帮我起草催款函",
                scripted(AiMessage.from(lead, List.of(ToolExecutionRequest.builder().id("q1").name("ask_user").arguments(askArgs).build()))));

        String finalSaved = savedContents.get(savedContents.size() - 1);
        System.out.println("finalSaved=" + finalSaved);
        assertEquals(1, countOccurrences(finalSaved, lead),
                "Lead text before native ask_user MUST appear once, got: " + finalSaved);
    }

    /**
     * XML tool round with lead text + ask_user: the lead text is saved once.
     */
    @Test
    void ce8_xmlAskUserWithLeadTextMustNotDuplicateLeadText() {
        String lead = "请确认以下付款节点：";
        String askArgs = "{\"question\":\"请选择付款方式\",\"options\":[\"一次付清\",\"分期付款\"]}";
        when(xml.containsToolCall(anyString())).thenAnswer(inv -> inv.getArgument(0, String.class).contains("<tool_code>"));
        when(xml.extractProcessName(anyString())).thenReturn(Optional.empty());
        when(xml.parse(anyString())).thenReturn(List.of(new XmlToolCallParser.ParsedCall("ask_user", askArgs, "ask_user(" + askArgs + ")")));
        runTurn("ce8", "帮我起草付款条款",
                scripted(AiMessage.from(lead + "<tool_code>ask_user(" + askArgs + ")</tool_code>")));

        String finalSaved = savedContents.get(savedContents.size() - 1);
        System.out.println("finalSaved=" + finalSaved);
        assertEquals(1, countOccurrences(finalSaved, lead),
                "Lead text before XML ask_user MUST appear once, got: " + finalSaved);
    }

    /**
     * Office/WPS add-in only reads `state_recovery.content`.
     * After a tool call with lead text, reconnecting during the next round must still show that text.
     */
    @Test
    void ce9_officeAddinRecoveryContentMustKeepTextShownBeforeToolCall() {
        String beforeTool = "我先为您核查合同第三条：";
        String afterTool = "核查结果如下：未发现违约金上限条款。";
        AtomicReference<String> recoveryJson = new AtomicReference<>();
        AtomicInteger call = new AtomicInteger();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) { gen(h); }
            @Override public void generate(List<ChatMessage> m, List<ToolSpecification> s, StreamingResponseHandler<AiMessage> h) { gen(h); }
            private void gen(StreamingResponseHandler<AiMessage> h) {
                if (call.getAndIncrement() == 0) {
                    h.onNext(beforeTool);
                    h.onComplete(Response.from(AiMessage.from(beforeTool, List.of(tool("read_file", "r1"))), new TokenUsage(100, 30)));
                } else {
                    h.onNext(afterTool);
                    recoveryJson.set(orchestrator.getRecoveryPayload(CONV, false));
                    h.onComplete(Response.from(AiMessage.from(afterTool), new TokenUsage(120, 40)));
                }
            }
        };
        runTurn("ce9", "请核查合同第三条", model);

        String payload = recoveryJson.get();
        System.out.println("recoveryPayload=" + payload);
        assertNotNull(payload);
        var obj = cn.hutool.json.JSONUtil.parseObj(payload);
        String legacyContent = obj.getStr("content", "");
        String eventsText = obj.getJSONArray("events").toString();
        assertTrue(eventsText.contains(beforeTool) && eventsText.contains(afterTool), "Desktop/Web events has both");
        assertTrue(legacyContent.contains(beforeTool),
                "Office/WPS add-in reads ONLY `content`: it MUST still contain text shown before tool call, got content=" + legacyContent);
    }

    private void runTurn(String key, String said, StreamingChatLanguageModel model) {
        sseEvents.clear();
        savedContents.clear();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
        req.setConversationId(CONV);
        req.setProjectId(42L);
        req.setMessage(said);
        req.setModel(MODEL);
        req.setClientRequestId(key);
        req.setSubmissionMode("steer");
        orchestrator.acceptInboxSubmission(inbox.submit(req, 7L).getId());
    }

    private static int countOccurrences(String text, String sub) {
        int n = 0, idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) { n++; idx += sub.length(); }
        return n;
    }

    private StreamingChatLanguageModel scripted(AiMessage... script) {
        AtomicInteger call = new AtomicInteger();
        return new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) { complete(h); }
            @Override public void generate(List<ChatMessage> m, List<ToolSpecification> s, StreamingResponseHandler<AiMessage> h) { complete(h); }
            private void complete(StreamingResponseHandler<AiMessage> h) {
                AiMessage reply = script[Math.min(call.getAndIncrement(), script.length - 1)];
                if (reply.text() != null && !reply.text().isEmpty()) h.onNext(reply.text());
                h.onComplete(Response.from(reply, new TokenUsage(100, 50)));
            }
        };
    }

    private static ToolExecutionRequest tool(String name, String id) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }

    private AgentInboxItemRepository inMemoryRepository() {
        AgentInboxItemRepository repo = mock(AgentInboxItemRepository.class);
        when(repo.saveAndFlush(any())).thenAnswer(inv -> { AgentInboxItem i = inv.getArgument(0); rows.put(i.getId(), i); return i; });
        when(repo.save(any())).thenAnswer(inv -> { AgentInboxItem i = inv.getArgument(0); rows.put(i.getId(), i); return i; });
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.getArgument(0))));
        when(repo.findConversationIdById(anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.getArgument(0))).map(AgentInboxItem::getConversationId));
        when(repo.findByConversationIdOrderByPositionAscCreatedAtAsc(anyString())).thenAnswer(inv -> list(inv.getArgument(0), null));
        when(repo.findByConversationIdAndStateOrderByPositionAscCreatedAtAsc(anyString(), anyString())).thenAnswer(inv -> list(inv.getArgument(0), inv.getArgument(1)));
        when(repo.findByConversationIdAndUserIdAndClientRequestId(anyString(), anyLong(), anyString())).thenAnswer(inv -> rows.values().stream()
                .filter(i -> Objects.equals(i.getConversationId(), inv.getArgument(0))
                        && Objects.equals(i.getUserId(), inv.getArgument(1))
                        && Objects.equals(i.getClientRequestId(), inv.getArgument(2))).findFirst());
        when(repo.findRestartCheckpoints(anyLong())).thenReturn(List.of());
        when(repo.findRemoteCheckpoints()).thenReturn(List.of());
        when(repo.findByState(anyString())).thenAnswer(inv -> rows.values().stream().filter(i -> Objects.equals(i.getState(), inv.getArgument(0))).toList());
        when(repo.findByRunIdAndState(anyString(), anyString())).thenAnswer(inv -> rows.values().stream()
                .filter(i -> Objects.equals(i.getRunId(), inv.getArgument(0)) && Objects.equals(i.getState(), inv.getArgument(1))).toList());
        return repo;
    }

    private List<AgentInboxItem> list(String conv, String state) {
        return rows.values().stream().filter(i -> Objects.equals(conv, i.getConversationId()))
                .filter(i -> state == null || Objects.equals(state, i.getState()))
                .sorted(Comparator.comparing(AgentInboxItem::getPosition)).toList();
    }
}
