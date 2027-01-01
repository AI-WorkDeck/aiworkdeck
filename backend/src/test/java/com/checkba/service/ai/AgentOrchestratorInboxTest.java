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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentOrchestratorInboxTest {
    private static final String CONV = "conv-inbox";
    private static final String MODEL = "qwen/qwen3.7-flash";

    private final Map<String, AgentInboxItem> rows = new ConcurrentHashMap<>();
    private final List<List<ChatMessage>> modelRequests = new CopyOnWriteArrayList<>();
    private final List<List<String>> modelToolNames = new CopyOnWriteArrayList<>();
    private final List<String> sseEvents = new CopyOnWriteArrayList<>();
    private AgentInboxService inbox;
    private AgentOrchestrator orchestrator;
    private ChatModelFactory modelFactory;
    private ToolRegistry tools;
    private ContextAssemblerService assembler;
    private ProjectAiMessageService messageService;
    private XmlToolCallParser xml;
    private com.checkba.service.ProjectMemberService members;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private AgentInboxItemRepository repository;
    private SkillRouter skills;

    @BeforeEach
    void setUp() {
        rows.clear();
        modelRequests.clear();
        sseEvents.clear();
        AgentInboxItemRepository repo = inMemoryRepository();
        repository = repo;
        sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            Object payload = inv.getArgument(2);
            sseEvents.add(inv.getArgument(1, String.class) + ":" + String.valueOf(payload));
            return null;
        })
                .when(sse).send(any(), any(), any());
        // 关流也记进同一条时间线：自动接续的那一轮必须在一条还开着的流上发事件
        doAnswer(inv -> {
            sseEvents.add("close:" + inv.getArgument(0, String.class));
            return null;
        }).when(sse).close(any(), anyLong());
        runState = mock(AgentRunStateService.class);
        inbox = new AgentInboxService(repo, sse, runState);

        modelFactory = mock(ChatModelFactory.class);
        // OpenRouter / intl channel: decision assist is available (patrol 1203-0430 gates it off on Bailian)
        when(modelFactory.decisionAssistAvailable()).thenReturn(true);
        messageService = mock(ProjectAiMessageService.class);
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        AtomicInteger assistantIds = new AtomicInteger();
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3) != null ? inv.getArgument(3) : (long) assistantIds.incrementAndGet());

        assembler = mock(ContextAssemblerService.class);
        doAnswer(inv -> {
            String prompt = inv.getArgument(2);
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"),
                    UserMessage.from(prompt == null ? "original" : prompt)));
        }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        tools = mock(ToolRegistry.class);
        when(tools.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(tools.resolve(anyString())).thenReturn(Optional.empty());
        skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(Optional.empty());
        xml = mock(XmlToolCallParser.class);
        when(xml.containsToolCall(any())).thenReturn(false);
        members = mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasReadPermission(42L, 7L)).thenReturn(true);
        orchestrator = newProcess();
    }

    private final com.checkba.service.ProjectFileAccessService fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);

    private AgentOrchestrator newProcess() {
        AiContextProperties props = new AiContextProperties();
        AgentOrchestrator created = new AgentOrchestrator(
                modelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                tools, skills, xml, mock(MemoryPipelineService.class), mock(ProjectFileService.class),
                mock(EditorBridgeService.class), mock(ConversationFileChangeService.class),
                mock(TodoListService.class), mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(props, new ContextCompressor(null, null, props)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new OfficePassStateStore());
        created.setInboxService(inbox);
        created.setFileAccess(fileAccess);
        org.springframework.test.util.ReflectionTestUtils.setField(created, "projectMemberService", members);
        return created;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"client,queue", "client,steer", "removed,queue", "removed,steer"})
    void permissionPatchSteerRejectsOldOwnerBeforeEditing(String change, String mode) {
        var item = inbox.submit(request("old instruction", "old", mode), 7L);
        revokeExecution(change);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("must not run")));
        when(messageService.canUseConversation(CONV, 7L)).thenReturn(true);
        var controller = new com.checkba.controller.ai.AgentInboxController(inbox, messageService, orchestrator);
        try (var auth = mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("owner")).thenReturn(7L);
            var edit = new com.checkba.controller.ai.AgentInboxController.EditRequest();
            edit.submissionMode = "steer";
            edit.expectedRevision = item.getRevision();
            assertEquals(403, controller.edit(CONV, item.getId(), edit, "owner").getStatusCode().value());
            assertEquals(1L, item.getRevision());
            assertEquals(mode, item.getSubmissionMode());
            assertEquals(AgentInboxService.PENDING, item.getState());
            assertTrue(modelRequests.isEmpty());
            verifyNoInteractions(assembler);
        }
    }

    @Test
    void restoredOfficeInboxReRegistersCapabilityBeforeLaunching() {
        var caps = new ClientCapabilityService();
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "clientCapabilities", caps);
        var input = request("resume office", "restored-office", "steer");
        input.setClientCapability("office");
        input.setOfficeHost("excel");
        var item = inbox.submit(input, 7L);
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator.setInboxService(inbox);
        var tasks = new ArrayList<Runnable>();
        orchestrator.setTurnExecutor(tasks::add);
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(ClientCapabilityService.Capability.OFFICE, caps.capabilityOf(CONV));
        assertEquals(ClientCapabilityService.OfficeHost.EXCEL, caps.officeHostOf(CONV));
        assertEquals(1, tasks.size());
    }

    @Test
    void missingTransientBodyCannotLeaveAnActiveRunOrCallModel() {
        var input = request("review", "body-missing", "steer");
        var context = new AiAgentController.ContextItem();
        context.setInlineContent("PRIVATE BODY");
        input.setActiveContext(context);
        var item = inbox.submit(input, 7L);
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator.setInboxService(inbox);
        assertThrows(AgentInboxService.InlineContentUnavailable.class,
                () -> orchestrator.acceptInboxSubmission(item.getId()));
        assertNull(orchestrator.activeRunId(CONV));
        assertEquals(AgentInboxService.PENDING, item.getState());
        verifyNoInteractions(assembler);
        assertTrue(modelRequests.isEmpty());
        var queued = new ArrayList<Runnable>();
        orchestrator.setTurnExecutor(queued::add);
        var retried = inbox.submit(input, 7L);
        assertEquals(item.getId(), retried.getId());
        assertNotNull(orchestrator.acceptInboxSubmission(retried.getId()));
        assertEquals(1, queued.size(), "full-body retry of the same unexecuted input must launch once");
        assertEquals(AgentInboxService.APPLIED, retried.getState());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"client", "removed"})
    void permissionRestoredPendingInboxRechecksBeforeClaim(String change) {
        var item = inbox.submit(request("restored old instruction", "restored", "steer"), 7L);
        // New service instance, same durable repository: no old in-memory admission survives.
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator.setInboxService(inbox);
        revokeExecution(change);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("must not run")));
        assertThrows(SecurityException.class, () -> orchestrator.acceptInboxSubmission(item.getId()));
        assertEquals(AgentInboxService.PENDING, item.getState());
        assertNull(orchestrator.activeRunId(CONV));
        assertTrue(modelRequests.isEmpty());
        verifyNoInteractions(assembler);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"client", "removed"})
    void permissionExecutorRechecksAfterAdmissionBeforeAnyContextOrModel(String change) {
        var tasks = new ArrayList<Runnable>();
        orchestrator.setTurnExecutor(tasks::add);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("must not run")));
        var item = inbox.submit(request("waiting for executor", "executor", "steer"), 7L);
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, tasks.size());
        revokeExecution(change);
        tasks.get(0).run();
        assertTrue(modelRequests.isEmpty());
        verifyNoInteractions(assembler);
        assertEquals(AgentInboxService.INTERRUPTED, item.getState());
        assertNull(orchestrator.activeRunId(CONV));
        assertTrue(sseEvents.stream().anyMatch(e -> e.startsWith("error:")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"client,queue", "removed,queue", "client,steer", "removed,steer"})
    void permissionQueueDrainAndSteeringRecheckAtExecutionBoundary(String change, String mode) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                "steer".equals(mode) ? AiMessage.from(List.of(tool("read", "r1"))) : AiMessage.from("done"),
                AiMessage.from("unauthorized follow-up")));
        if ("queue".equals(mode)) {
            doAnswer(inv -> { entered.countDown(); await(release); return null; })
                    .when(runState).mark(eq(CONV), eq(AgentRunStateService.RunStatus.FINISHED));
        }
        var first = inbox.submit(request("initial authorized turn", "first-permission", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var pending = inbox.submit(request("old follow-up", "pending-permission", mode), 7L);
        revokeExecution(change);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(1, modelRequests.size(), "revoked pending input must not reach another model call");
        assertEquals(AgentInboxService.PENDING, pending.getState());
        verify(messageService, never()).saveMessage(any(), any(), eq(CONV), eq("USER"), eq("old follow-up"), any(), any());
        assertNull(orchestrator.activeRunId(CONV));
    }

    @Test
    void permissionRestoredAuthorizedMemberStillRunsAndProjectlessInputStaysDenied() {
        var item = inbox.submit(request("allowed after restore", "allowed", "steer"), 7L);
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator.setInboxService(inbox);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, modelRequests.size());
        var personal = request("no project", "personal", "steer");
        personal.setProjectId(null);
        var noProject = inbox.submit(personal, 7L);
        assertThrows(SecurityException.class, () -> orchestrator.acceptInboxSubmission(noProject.getId()));
        assertEquals(1, modelRequests.size());
        assertEquals(AgentInboxService.PENDING, noProject.getState());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"每天 06:56 把这周要办的事列给我,还没有设成,false", "每天 06:56 把这周要办的事列给我,还没有设成,true",
            "每天 06:56 提醒我看期限；请停止,没有新设定时任务,false", "每天 06:56 提醒我看期限；请停止,没有新设定时任务,true"})
    void anInterjectionCancelsTheClosingSentence(String text, String sentence, boolean interject) throws Exception {
        var assignments = mock(com.checkba.service.ai.tools.AssignmentTools.class);
        when(assignments.offeredIn(any(), any(), anyString())).thenReturn(true);
        orchestrator.setAssignmentTools(assignments);
        when(tools.hasTool("create_assignment")).thenReturn(true);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("好的。")));
        var ask = request(text, "clock-first", "steer");
        ask.setMode("AGENT");
        var first = inbox.submit(ask, 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        if (interject) inbox.submit(request("算了不用设", "clock-steer", "steer"), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(2, modelRequests.size());
        assertEquals(!interject, sseEvents.stream().anyMatch(e -> e.contains(sentence)), sseEvents.toString());
    }

    /** dev-board#2895: the lawyer asked, then took it back while the turn was running: a card, nothing written. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"算了,0", "Never mind.,0", "字体用宋体,1"})
    void aWithdrawalSentDuringTheTurnRevokesTheScheduleRequest(String interjection, int expected) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger written = new AtomicInteger();
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(tools.execute(eq("task_create"), any(), any())).thenAnswer(inv -> {
            if (!ScheduleConfirmation.proposing()) written.incrementAndGet();
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(tools.hasTool("task_create")).thenReturn(true);
        var create = ToolExecutionRequest.builder().id("t1").name("task_create").arguments("{\"title\":\"Hearing\",\"dueDate\":\"2027-01-05\"}").build();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))),
                AiMessage.from(List.of(create)), AiMessage.from("好的。")));
        var ask = request("把开庭加到日程", "schedule-first", "steer");
        ask.setMode("AGENT");
        var first = inbox.submit(ask, 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        inbox.submit(request(interjection, "schedule-steer", "steer"), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(expected, written.get());
        assertEquals(expected == 0, sseEvents.stream().anyMatch(e -> e.startsWith("ask_user:")), sseEvents.toString());
    }

    /**
     * dev-board#2863: "official AI, this once" given in a turn outlives a message sent while that turn still runs,
     * joined to it or queued behind it. A message sent after the turn has ended ends it.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"steer,true", "queue,true", "after,false"})
    void onlyAMessageAfterTheTurnEndsAnUnusedOfficialImagePermit(String when, boolean stillGood) throws Exception {
        var permits = new com.checkba.service.ai.own.OfficialImagePermits();
        orchestrator.setOfficialImageForTest(null, permits);
        var scope = com.checkba.service.ai.own.OfficialImagePermits.Scope.forDeck(
                7L, 42L, CONV, "deepseek", "t", null, "f", "s", "zh");
        var permit = new java.util.concurrent.atomic.AtomicReference<String>();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            permit.set(permits.issue(scope));
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("好的。")));
        var ask = request("做一份 PPT", "image-first", "steer");
        ask.setMode("AGENT");
        var first = inbox.submit(ask, 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AgentInboxItem next = null;
        if (!"after".equals(when)) {
            next = inbox.submit(request("字体大一点", "image-next", when), 7L);
            orchestrator.acceptInboxSubmission(next.getId());
        }
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        if (next == null) {
            next = inbox.submit(request("先不做了", "image-next", "steer"), 7L);
            orchestrator.acceptInboxSubmission(next.getId());
        }
        assertEquals(AgentInboxService.APPLIED, inbox.require(next.getId()).getState(), "the second message was handled");
        assertEquals("steer".equals(when), inbox.require(first.getId()).getRunId()
                .equals(inbox.require(next.getId()).getRunId()), "joined the same turn, or a turn of its own");
        assertEquals(stillGood, permits.consume(permit.get(), scope));
    }

    /**
     * dev-board#2863: pressing "use official AI, this once" is itself a new message. It must not end the approval it
     * gives, and the PPT window has to be told the turn of that press, not the turn that stopped at the card.
     */
    @Test
    void theApprovedReplayNamesTheTurnThatApprovedItAndKeepsItsPermit() {
        var account = new com.checkba.service.ai.own.OwnAiRoutingFixture("http://127.0.0.1:9");
        account.selection.setActive("deepseek");
        var permits = new com.checkba.service.ai.own.OfficialImagePermits(
                java.time.Clock.systemUTC(), account.accounts, account.selection);
        orchestrator.setOfficialImageForTest(account.routing, permits);
        when(modelFactory.usesOwnAccount()).thenReturn(true);
        when(modelFactory.resolveEffectiveModelId(any())).thenReturn(MODEL);
        when(modelFactory.effectiveModelSupportsTools(any())).thenReturn(true);
        var bridge = new EditorBridgeService(sse, new com.fasterxml.jackson.databind.ObjectMapper(), null);
        bridge.setAgentInboxService(inbox);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "editorBridgeService", bridge);
        var packs = mock(com.checkba.service.pack.NativePackService.class);
        when(packs.isReady(anyString())).thenReturn(true);
        var pptx = new com.checkba.service.ai.tools.PptxTools(
                null, null, null, bridge, null, null, null, null, null, null, packs);
        org.springframework.test.util.ReflectionTestUtils.setField(pptx, "ownAiRouting", account.routing);
        when(tools.execute(eq("pptx_generate"), any(), any())).thenAnswer(inv -> {
            // As ToolRegistry does: the context the orchestrator handed over is on the thread while the tool runs
            com.checkba.service.ai.tools.ToolContextHolder.set(inv.getArgument(2));
            try {
                var a = cn.hutool.json.JSONUtil.parseObj(inv.<String>getArgument(1));
                return new ToolRegistry.ToolResult(pptx.pptx_generate(a.getStr("topic"), 42L, a.getLong("parentId"),
                        a.getStr("fileName"), a.getStr("style"), a.getStr("language")), null, true);
            } finally {
                com.checkba.service.ai.tools.ToolContextHolder.clear();
            }
        });

        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(
                ToolExecutionRequest.builder().id("t1").name("pptx_generate")
                        .arguments("{\"topic\":\"股东会材料\"}").build()))));
        var ask = request("做一份 PPT", "turn-asked", "steer");
        ask.setMode("AGENT");
        var asked = inbox.submit(ask, 7L);
        orchestrator.acceptInboxSubmission(asked.getId());
        assertEquals(List.of(), pptWindows(), "nothing opens before the user answers");
        String card = cn.hutool.json.JSONUtil.parseObj(rows.get(asked.getId()).getRequestJson())
                .getStr("_pendingCallQuestionId");

        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("好的。")));
        var press = request("<ask_user_answer id=\"" + card + "\">\nQuestion: q\nSelected:\n- "
                + com.checkba.service.ai.own.OfficialImageConfirmation.USE_OFFICIAL_ZH + "\n</ask_user_answer>",
                "turn-approved", "steer");
        press.setMode("AGENT");
        var pressed = inbox.submit(press, 7L);
        orchestrator.acceptInboxSubmission(pressed.getId());

        assertNotEquals(rows.get(asked.getId()).getRunId(), rows.get(pressed.getId()).getRunId(), "two turns");
        assertEquals(1, pptWindows().size(), sseEvents.toString());
        var window = pptWindows().get(0);
        assertEquals("turn-approved", window.getStr("clientRequestId"));
        assertTrue(permits.consume(window.getStr("officialPermit"),
                com.checkba.service.ai.own.OfficialImagePermits.Scope.forDeck(7L, 42L, CONV, "deepseek",
                        window.getStr("topic"), window.getLong("parentId"), window.getStr("fileName"),
                        window.getStr("style"), window.getStr("language"))), "still good after the approving turn");
    }

    /** One official-image card on a conversation with the user's own account, over the real inbox. */
    private final class OfficialCard {
        final com.checkba.service.ai.own.OwnAiRoutingFixture account =
                new com.checkba.service.ai.own.OwnAiRoutingFixture("http://127.0.0.1:9");
        com.checkba.service.ai.own.OfficialImagePermits permits;
        final AtomicInteger ran = new AtomicInteger();
        final List<String> issued = new CopyOnWriteArrayList<>();
        final AtomicInteger seq = new AtomicInteger();
        String card;

        OfficialCard() {
            account.selection.setActive("deepseek");
            useNewPermits();
            when(modelFactory.usesOwnAccount()).thenReturn(true);
            when(modelFactory.resolveEffectiveModelId(any())).thenReturn(MODEL);
            when(modelFactory.effectiveModelSupportsTools(any())).thenReturn(true);
            when(tools.execute(eq("pptx_generate"), any(), any())).thenAnswer(inv -> {
                ran.incrementAndGet();
                String permit = com.checkba.service.ai.own.OfficialImageConfirmation.takeApprovedPermit(
                        CONV, com.checkba.service.ai.own.OfficialImagePermits.Action.DECK);
                if (permit != null) issued.add(permit);
                return new ToolRegistry.ToolResult("ok", null, true);
            });
            ask();
        }

        /** What an app restart leaves behind: the inbox rows, and permits that know nothing. */
        void useNewPermits() {
            permits = new com.checkba.service.ai.own.OfficialImagePermits(
                    java.time.Clock.systemUTC(), account.accounts, account.selection);
            orchestrator.setOfficialImageForTest(account.routing, permits);
        }

        void ask() {
            AgentInboxItem asked = send("做一份 PPT", AiMessage.from(List.of(ToolExecutionRequest.builder()
                    .id("t1").name("pptx_generate").arguments("{\"topic\":\"股东会材料\"}").build())));
            card = cn.hutool.json.JSONUtil.parseObj(rows.get(asked.getId()).getRequestJson())
                    .getStr("_pendingCallQuestionId");
            assertNotNull(card);
        }

        AgentInboxItem send(String text, AiMessage reply) {
            when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(reply));
            var r = request(text, "card-" + seq.incrementAndGet(), "steer");
            r.setMode("AGENT");
            AgentInboxItem item = inbox.submit(r, 7L);
            orchestrator.acceptInboxSubmission(item.getId());
            return item;
        }

        void useOfficialOnce() {
            send("<ask_user_answer id=\"" + card + "\">\nQuestion: q\nSelected:\n- "
                    + com.checkba.service.ai.own.OfficialImageConfirmation.USE_OFFICIAL_ZH + "\n</ask_user_answer>",
                    AiMessage.from("好的。"));
        }

        void account(String provider, String key) {
            var next = new HashMap<String, com.checkba.service.ai.own.OwnAiAccounts.Account>();
            next.put("deepseek", new com.checkba.service.ai.own.OwnAiAccounts.Account("fake-deepseek", null));
            next.put("custom", new com.checkba.service.ai.own.OwnAiAccounts.Account("", "http://127.0.0.1:9"));
            next.put(provider, new com.checkba.service.ai.own.OwnAiAccounts.Account(key, null));
            account.accounts.replaceAll(next);
        }

        /** The old card runs nothing and says why; the tool asked again gives a new card that works. */
        void mustBeAskedAgain() {
            useOfficialOnce();
            assertEquals(0, ran.get(), "the old card must not run");
            String told = modelRequests.get(modelRequests.size() - 1).stream()
                    .map(m -> text(m)).reduce("", (a, b) -> a + "\n" + b);
            assertTrue(told.contains("应用重启过"), told);
            assertFalse(told.contains("不要重试"), told);
            ask();
            useOfficialOnce();
            assertEquals(1, ran.get(), "a new card works");
        }
    }

    @Test
    void anOfficialImageCardEndsWhenTheAccountIsSwitchedAwayAndBack() {
        var c = new OfficialCard();
        c.account.selection.setActive(null);
        c.account.selection.setActive("deepseek");
        c.mustBeAskedAgain();
    }

    @Test
    void anOfficialImageCardEndsWhenItsAccountGetsANewKey() {
        var c = new OfficialCard();
        c.account("deepseek", "new-synthetic-key");
        c.mustBeAskedAgain();
    }

    /** The turn that asked is over by the time the user presses stop, so no run is active. */
    @Test
    void anOfficialImageCardEndsWhenTheConversationIsStopped() {
        var c = new OfficialCard();
        assertFalse(orchestrator.hasActiveRun(CONV));
        orchestrator.setCancelled(CONV);
        c.mustBeAskedAgain();
    }

    @Test
    void anOfficialImageCardEndsWhenTheAppRestarts() {
        var c = new OfficialCard();
        c.useNewPermits();
        c.mustBeAskedAgain();
    }

    @Test
    void anOfficialImageApprovalIsWithdrawnWhenTheToolFails() {
        var c = new OfficialCard();
        doThrow(new IllegalStateException("injected")).when(tools).execute(eq("pptx_generate"), any(), any());
        c.useOfficialOnce();
        verify(tools).execute(eq("pptx_generate"), any(), any());
        assertNull(com.checkba.service.ai.own.OfficialImageConfirmation.takeApprovedPermit(
                CONV, com.checkba.service.ai.own.OfficialImagePermits.Action.DECK), "nothing left to pick up");
    }

    @Test
    void anOfficialImageCardSurvivesRedeliveredAndUnrelatedAccounts() {
        var c = new OfficialCard();
        c.account("deepseek", "fake-deepseek");   // the shell sends the same accounts again
        c.account("claude", "fake-claude");       // another provider, not in use, is saved
        c.useOfficialOnce();
        c.useOfficialOnce();
        assertEquals(1, c.ran.get());
        assertEquals(1, c.issued.size());
    }

    @Test
    void stopAndAnswerAtTheSameTimeNeverLeaveALivePermit() throws Exception {
        for (int i = 0; i < 200; i++) {
            setUp();
            var c = new OfficialCard();
            var start = new CountDownLatch(1);
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread answer = new Thread(() -> {
                try { start.await(); c.useOfficialOnce(); } catch (Throwable e) { failure.set(e); }
            });
            Thread stop = new Thread(() -> {
                try { start.await(); orchestrator.setCancelled(CONV); } catch (Throwable e) { failure.set(e); }
            });
            answer.start();
            stop.start();
            start.countDown();
            answer.join(5000);
            stop.join(5000);
            assertFalse(answer.isAlive() || stop.isAlive());
            assertNull(failure.get());
            var live = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(c.permits, "entries");
            assertTrue(live.isEmpty(), "round " + i + ": a permit outlived the stop");
        }
    }

    private List<cn.hutool.json.JSONObject> pptWindows() {
        return sseEvents.stream().filter(e -> e.startsWith("client_action:") && e.contains("ppt_config_required"))
                .map(e -> cn.hutool.json.JSONUtil.parseObj(e.substring("client_action:".length()))).toList();
    }

    // ---------------------------------------------------------------- assistant workspace (dev-board#2588)

    private com.checkba.service.assistant.AssistantChatPolicy assistantWorkspace(ClientCapabilityService caps) {
        var policy = mock(com.checkba.service.assistant.AssistantChatPolicy.class);
        when(policy.isAssistantWorkspace(42L)).thenReturn(true);
        when(tools.assistantChatSpecifications(CONV)).thenReturn(List.of(
                ToolSpecification.builder().name("list_matters").description("d").build()));
        wire(policy, caps);
        return policy;
    }

    private void wire(com.checkba.service.assistant.AssistantChatPolicy policy, ClientCapabilityService caps) {
        orchestrator.setAssistantChatPolicy(policy);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "clientCapabilities", caps);
    }

    private static AiAgentController.AgentChatRequest withOpenDocument(AiAgentController.AgentChatRequest r) {
        var open = new AiAgentController.ContextItem();
        open.setId("99"); open.setName("another-matter.docx"); open.setFileType("docx");
        r.setActiveContext(open);
        r.setClientCapability("lowa");
        return r;
    }

    /** dev-board#2801: the reminder about edits made since the last turn quotes the document; not for a file kept from the AI. */
    @Test
    void theEditReminderQuotesNothingFromAFileKeptFromTheAi() {
        var files = (ProjectFileService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "projectFileService");
        var open = new com.checkba.model.entity.ProjectFile();
        open.setId(99L); open.setProjectId(42L);
        when(files.findFile(99L)).thenReturn(Optional.of(open));
        var ledger = (EditStateLedger) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "editLedger");
        ledger.recordAiLeft(7L, CONV, new EditStateLedger.Snapshot(99L, "合同.docx", List.of("甲方：青禾示例有限公司"),
                List.of(new EditStateLedger.Revision("r1", "Insert", "青禾示例有限公司"))));
        ledger.reconcile(7L, CONV, new EditStateLedger.Snapshot(99L, "合同.docx", List.of("甲方："), List.of()), false);
        ledger.forgetBaseline(7L, CONV, 99L);
        // a new list each turn: the note is written into the list
        org.mockito.Mockito.doAnswer(i -> new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("改一下"),
                AiMessage.from("<tool_code>doc_replace_text({})</tool_code>"), dev.langchain4j.data.message.UserMessage.from("继续"))))
                .when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));

        orchestrator.acceptInboxSubmission(inbox.submit(withOpenDocument(request("继续", "edit-1", "steer")), 7L).getId());
        assertTrue(modelRequests.get(0).toString().contains("青禾示例有限公司"), "control: " + modelRequests);

        modelRequests.clear();
        open.setAiBlocked(true);
        orchestrator.acceptInboxSubmission(inbox.submit(withOpenDocument(request("继续", "edit-2", "steer")), 7L).getId());
        assertEquals(1, modelRequests.size());
        assertFalse(modelRequests.get(0).toString().contains("青禾示例有限公司"), modelRequests.toString());
    }

    /** dev-board#2801: a mark set while an answer is being written does not take back what that answer already read. */
    @Test
    void anAnswerInProgressKeepsWhatItAlreadyRead() {
        var files = (ProjectFileService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "projectFileService");
        var original = new com.checkba.model.entity.ProjectFile();
        original.setId(98L); original.setProjectId(42L);
        when(files.findFile(98L)).thenReturn(Optional.of(original));
        when(tools.hasTool("read")).thenReturn(true);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            var read = new ToolRegistry.ToolResult("甲方：青禾示例有限公司", null, true);
            original.setAiBlocked(true); // the lawyer sets it right after the read
            original.setAiBlockedAt(java.time.LocalDateTime.now());
            return read;
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("甲方已核对。")));
        var ask = request("核对甲方", "in-progress", "steer");
        ask.setMode("AGENT");
        orchestrator.acceptInboxSubmission(inbox.submit(ask, 7L).getId());
        assertEquals(2, modelRequests.size(), "the turn goes on to its answer");
        assertTrue(modelRequests.get(1).toString().contains("甲方：青禾示例有限公司"), modelRequests.get(1).toString());
        assertTrue(sseEvents.toString().contains("甲方已核对。"), sseEvents.toString());
    }

    @Test
    void steeringAnAssistantChatBringsNoEditorAndNoOpenDocument() throws Exception {
        var caps = new ClientCapabilityService();
        assistantWorkspace(caps);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var contexts = new CopyOnWriteArrayList<com.checkba.service.ai.tools.ToolContext>();
        var capability = new CopyOnWriteArrayList<ClientCapabilityService.Capability>();
        when(tools.execute(eq("list_matters"), any(), any())).thenAnswer(inv -> {
            contexts.add(inv.getArgument(2));
            capability.add(caps.capabilityOf(CONV));
            if (contexts.size() == 1) { entered.countDown(); await(release); }
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("list_matters", "a"))),
                AiMessage.from(List.of(tool("list_matters", "b"))), AiMessage.from("done")));
        var first = inbox.submit(withOpenDocument(request("first", "as-1", "steer")), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        // 第二条消息：客户端照常把会话重记成桌面编辑器，并带上此刻开着的别的案件的文档
        caps.record(CONV, "lowa");
        inbox.submit(withOpenDocument(request("second", "as-2", "steer")), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(3, modelRequests.size());
        assertEquals(2, contexts.size());
        assertTrue(contexts.stream().allMatch(c -> c.activeFileId() == null), contexts.toString());
        assertEquals(List.of(ClientCapabilityService.Capability.NONE, ClientCapabilityService.Capability.NONE), capability);
        var active = org.mockito.ArgumentCaptor.forClass(AiAgentController.ContextItem.class);
        verify(assembler, times(2)).assemble(any(), any(), any(), any(), active.capture(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(Arrays.asList(null, null), active.getAllValues());
        verify(tools, never()).getAllSpecifications(any(), any());
    }

    /** 先用英文问、运行中改口要中文：中文回答就是律师要的，不再追加一次英文重写（dev-board#2872）；反过来则要重写。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"Please summarize the termination clause., 改用中文，先给我结论。, 2",
            "请总结解除条款, Please summarize the termination clause in plain words., 3"})
    void aMessageSentWhileRunningDecidesTheReplyLanguage(String asked, String steered, int requests) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))),
                AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_ZH_REPLAY + "</final>"),
                AiMessage.from("<final>" + ReplyLanguageCheckTest.NOTE_EN_REPLAY + "</final>")));
        var first = inbox.submit(request(asked, "lang-1", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        inbox.submit(request(steered, "lang-2", "steer"), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(requests, modelRequests.size());
    }

    /** 中途插的一句以「记住：」开头：照原字存一次；开头那条没有这样写，不存。 */
    @Test
    void aSteeredRememberMessageIsStoredOnce() throws Exception {
        var policy = assistantWorkspace(new ClientCapabilityService());
        when(policy.remember(any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("list_matters"), any(), any())).thenAnswer(inv -> {
            if (entered.getCount() > 0) { entered.countDown(); await(release); }
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("list_matters", "a"))),
                AiMessage.from(List.of(tool("list_matters", "b"))), AiMessage.from("已记住：对方财务姓周")));
        var first = inbox.submit(request("起草一封催告函，另外记住：函已发出", "rm-1", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        inbox.submit(request("记住：对方财务姓周", "rm-2", "steer"), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        verify(policy, times(1)).remember(any(), any(), any(), any());
        verify(policy).remember(42L, 7L, "对方财务姓周", CONV);
        // 开头那条要记的没有存，那条回答开头就说了；插话的这条存了，不再说
        String events = sseEvents.toString();
        assertTrue(events.contains("已记住：对方财务姓周"), events);
        assertEquals(2, events.split("没有存进记忆", -1).length, events);
        assertTrue(events.indexOf("没有存进记忆") < events.indexOf("已记住：对方财务姓周"), events);
    }

    /** 模型正停下来问律师时到的「记住：」：留在待处理里，律师答完卡的那一轮开头就存，不丢也不当成答案。 */
    @Test
    void aRememberMessageArrivingWithAQuestionCardIsStoredInTheNextTurn() {
        var policy = assistantWorkspace(new ClientCapabilityService());
        when(policy.remember(any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        var late = new java.util.concurrent.atomic.AtomicReference<AgentInboxItem>();
        when(tools.execute(eq("ask_user"), any(), any())).thenAnswer(inv -> {
            late.set(inbox.submit(request("记住：对方财务姓周", "card-2", "steer"), 7L));
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(ToolExecutionRequest.builder().id("q").name("ask_user")
                .arguments("{\"question\":\"哪个案件？\",\"options\":[\"甲\",\"乙\"]}").build())), AiMessage.from("好的")));
        orchestrator.acceptInboxSubmission(inbox.submit(request("起草一封催告函", "card-1", "steer"), 7L).getId());
        assertEquals(1, modelRequests.size(), "the turn stopped at the card");
        assertEquals(AgentInboxService.PENDING, late.get().getState());
        verify(policy, never()).remember(any(), any(), any(), any());

        orchestrator.acceptInboxSubmission(inbox.submit(request("<ask_user_answer id=\"x\">\nQuestion: 哪个案件？\nSelected:\n- 甲\n</ask_user_answer>", "card-3", "steer"), 7L).getId());
        verify(policy, times(1)).remember(42L, 7L, "对方财务姓周", CONV);
        assertEquals(AgentInboxService.APPLIED, late.get().getState());
        assertTrue(sseEvents.toString().contains("已记住：对方财务姓周"));
    }

    private static final String LATE_ZH = "文中有的违约金或利息金额，在能读到的文件里没有找到，可能是 AI 算的，请核对后再用。";
    private static final String UNFINISHED_ZH = "文中有的违约金或利息金额，没有在这次读到的内容里找到，可能是 AI 自己算的；项目里还有文件没有查完，请核对后再用。";
    private static final String UNFINISHED_EN = "Some penalty or interest amounts were not found in what was read this time and may have been calculated by AI. Some files in the project have not been checked yet. Please check the amounts before use.";
    private static final String NO_MATTER_ZH = "文中有的违约金或利息金额，没有在这次读到的内容里找到，可能是 AI 自己算的，请核对后再用。";
    private static final String LATE_EN = "Some penalty or interest amounts were not found in the files that could be read and may have been calculated by AI. Please check them before use.";

    /**
     * 一轮普通对话，模型依次回 replies；返回收尾时给律师看的那一句（没有就是空串）。
     * 每次都核对：显示的与存下的是同一句（只显示没存、只存没显示都会红），正文与正文增量里绝没有它。
     */
    private String lateChargeTurn(String key, String said, com.checkba.service.assignment.MatterAmounts matter, AiMessage... replies) {
        if (FileReadLedger.given(CONV) != null) FileReadLedger.given(CONV).clear();   // 账本是静态的：别的测试在同一个对话里说过的数不算
        orchestrator.matterAmounts = matter;
        sseEvents.clear();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(replies));
        clearInvocations(messageService);
        orchestrator.acceptInboxSubmission(inbox.submit(request(said, key, "steer"), 7L).getId());
        String end = sseEvents.stream().filter(e -> e.startsWith("bubble_end:")).reduce((a, b) -> b).orElseThrow();
        String shown = cn.hutool.json.JSONUtil.parseObj(end.substring("bubble_end:".length())).getStr("amountNote", "");
        var saves = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage")).toList();
        Object[] last = saves.get(saves.size() - 1).getArguments();
        assertEquals(shown, last.length < 8 ? "" : last[7], "shown and stored must be the same sentence");
        for (var save : saves) assertFalse(save.getArgument(4, String.class).contains("能读到的文件里") || save.getArgument(4, String.class).contains("这次读到的内容里") || save.getArgument(4, String.class).contains("were not found in"), "never part of the answer");
        for (String e : sseEvents) if (!e.startsWith("bubble_end:")) assertFalse(e.contains("能读到的文件里") || e.contains("这次读到的内容里") || e.contains("were not found in"), e);
        return shown;
    }

    private void system(String text) {
        doAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from(text), UserMessage.from(String.valueOf((Object) inv.getArgument(2))))))
                .when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private void history(String earlierAnswer) {
        doAnswer(inv -> new ArrayList<ChatMessage>(List.of(UserMessage.from("前一问"), AiMessage.from(earlierAnswer), UserMessage.from(String.valueOf((Object) inv.getArgument(2))))))
                .when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** Word、WPS 窗格里打开的文档只内联在系统提示里：里面写着的金额是有出处的。对话摘要、打开的助理草稿不算。 */
    @Test
    void anAmountInTheOpenDocumentGetsNoNotice() {
        AiMessage answer = AiMessage.from("合同第八条约定违约金5,123元。");
        system("rules <active_document name=\"合同.docx\"><![CDATA[第八条 逾期超过30日的，另付违约金5,123元。]]></active_document>");
        assertEquals("", lateChargeTurn("open-doc", "这份合同的违约金是多少", matterWith(true), answer));
        system("rules <file id=\"9\" name=\"别的案件.docx\" project=\"乙案\"><![CDATA[违约金5,123元。]]></file>");
        assertEquals("", lateChargeTurn("open-file", "附件里的违约金是多少", matterWith(true), answer));
        system("[对话历史摘要] 助理算出违约金5,123元");
        assertTrue(lateChargeTurn("open-none", "违约金是多少", matterWith(true), answer).contains(LATE_ZH));
        var files = (ProjectFileService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "projectFileService");
        when(files.findFile(9L)).thenReturn(Optional.of(new com.checkba.model.entity.ProjectFile()));
        var matter = matterWith(true);
        when(matter.draft(any())).thenReturn(true);
        system("rules <active_document id=\"9\" name=\"草稿.docx\"><![CDATA[违约金5,123元。]]></active_document>");
        assertTrue(lateChargeTurn("open-draft", "违约金是多少", matter, answer).contains(LATE_ZH));
    }

    private static com.checkba.service.assignment.MatterAmounts matterWith(boolean clear, String... numbers) {
        var matter = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(matter.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new com.checkba.service.assignment.MatterAmounts.Found(
                new java.util.TreeSet<>(java.util.Arrays.stream(numbers).map(java.math.BigDecimal::new).toList()), clear));
        return matter;
    }

    /** dev-board#2810：回答里有文件里找不到的违约金金额，收尾时另给一句并点出金额；只写了比率、天数或本金的不给；查文件出错、没查完也要提醒，说清还有文件没查完。 */
    @Test
    void aChatAnswerWithALateChargeNotFoundInTheFilesGetsTheNotice() {
        String zh = lateChargeTurn("lc-zh", "欠租情况怎么样", matterWith(true), AiMessage.from("逾期违约金截至今天约2,265元（10月1,215元 + 11月750元 + 12月300元）"));
        assertEquals(LATE_ZH + "（指：2,265元、1,215元、750元等）", zh);
        String en = lateChargeTurn("lc-en", "how is the rent", matterWith(true), AiMessage.from("Late charges to date come to RMB 2,265."));
        assertEquals(LATE_EN + " (Amounts: RMB 2,265.)", en);
        String none = lateChargeTurn("lc-none", "欠租情况怎么样", matterWith(true), AiMessage.from("每日千分之三（年化约109.5%），10月租金已逾期81天，欠付租金90,000元。"));
        assertEquals("", none);
        AiMessage answer = AiMessage.from("违约金合计2,265元。");
        var broken = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(broken.of(any(), any(), anyBoolean(), anyBoolean())).thenThrow(new IllegalStateException("disk"));
        assertEquals(UNFINISHED_ZH + "（指：2,265元）", lateChargeTurn("lc-broken", "欠租情况怎么样", broken, answer), "the files could not be checked: still an amount the AI worked out");
        assertEquals(LATE_ZH + "（指：2,265元）", lateChargeTurn("lc-one", "欠租情况怎么样", matterWith(true), answer));
        assertEquals(UNFINISHED_ZH + "（指：2,265元）", lateChargeTurn("lc-unclear", "欠租情况怎么样", matterWith(false), answer), "not every file was looked at: still an amount the AI worked out");
        assertEquals(UNFINISHED_EN + " (Amounts: RMB 2,265.)", lateChargeTurn("lc-unclear-en", "how is the rent", matterWith(false), AiMessage.from("Late charges to date come to RMB 2,265.")));
        assertEquals("", lateChargeTurn("lc-unclear-found", "欠租情况怎么样", matterWith(false, "2265"), answer), "found before the time ran out: it has a source");
    }

    /** 0.99.0 实录：金额在前一段，后面又起了一轮，最后一段没有金额；工具轮里先说的金额也一样。律师看到的是整段，提醒要在。 */
    @Test
    void anAmountShownInAnEarlierRoundStillGetsTheNotice() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        AiMessage withTool = AiMessage.from("违约金合计30,660元。我再核对一下。", List.of(tool("calculate", "c")));
        assertEquals(LATE_ZH + "（指：30,660元）", lateChargeTurn("early-tool", "每个月的违约金是多少", matterWith(true), withTool, AiMessage.from("以上就是结果。")));
        assertEquals("", lateChargeTurn("early-tool-found", "每个月的违约金是多少", matterWith(true, "30660"), withTool, AiMessage.from("以上就是结果。")));
        // 口头说建好了、其实没建：纠正一轮，金额只在被纠正的那一段里
        int before = modelRequests.size();
        assertEquals(LATE_ZH + "（指：30,660元）", lateChargeTurn("early-nudge", "新建一份催款函文件，再算一下违约金", matterWith(true),
                AiMessage.from("已新建文件《催款函》。违约金合计30,660元。"), AiMessage.from("催款函没有建成，请稍后再试。")));
        assertEquals(2, modelRequests.size() - before, "the corrective round must have run");
    }

    /** 停下来问律师、等审批时，前面已经给出的金额照样提醒。 */
    @Test
    void anAmountBeforeAQuestionGetsTheNotice() {
        assertEquals(LATE_ZH + "（指：30,660元）", lateChargeTurn("ask-amount", "违约金是多少", matterWith(true),
                AiMessage.from("按全部未付算，违约金合计30,660元。<question>哪几个月没有付？</question>")));
    }

    /** 金额只写在 ask_user 问题卡上（问题、选项、选项说明），卡片外一个字也没有：照样提醒。选项里只写一个金额，说的是什么在问题里。 */
    @Test
    void anAmountOnlyInTheQuestionCardGetsTheNotice() {
        when(tools.isReadOnlyTool("ask_user")).thenReturn(true);
        when(tools.execute(eq("ask_user"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        assertEquals(LATE_ZH + "（指：30,660元）", askTurn("card-question", matterWith(true), "按全部未付算，违约金合计30,660元。请问哪几个月没有付？", "9月到11月", ""));
        assertEquals(LATE_ZH + "（指：30,660元）", askTurn("card-option", matterWith(true), "违约金按哪个数写？", "30,660元", ""));
        assertEquals(LATE_ZH + "（指：30,660元）", askTurn("card-description", matterWith(true), "哪几个月没有付？", "全部未付", "违约金合计30,660元"));
        assertEquals("", askTurn("card-found", matterWith(true, "30660"), "违约金按哪个数写？", "30,660元", ""), "written in a file");
        assertEquals("", askTurn("card-other", matterWith(true), "哪几个月没有付？", "全部未付", "欠付租金合计84,000元"), "not a late charge");
    }

    private String askTurn(String key, com.checkba.service.assignment.MatterAmounts matter, String question, String label, String description) {
        String args = cn.hutool.json.JSONUtil.createObj().set("question", question).set("options", List.of(
                Map.of("label", label, "description", description), Map.of("label", "先不写", "description", ""))).toString();
        return lateChargeTurn(key, "帮我算一下", matter, AiMessage.from(List.of(ToolExecutionRequest.builder().id("q").name("ask_user").arguments(args).build())));
    }

    /** 前面已经给出金额，最后一轮却没有正文：照样提醒，也存得下来，而且不动已经存好的正文。 */
    @Test
    void anAmountFollowedByAnEmptyLastRoundGetsTheNotice() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        AiMessage withTool = AiMessage.from("违约金合计30,660元。我再核对一下。", List.of(tool("calculate", "c")));
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        assertEquals(LATE_ZH + "（指：30,660元）", lateChargeTurn("empty-tool", "违约金是多少", matterWith(true), withTool, empty));
        var saved = mockingDetails(messageService).getInvocations().stream().filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class)).toList();
        assertTrue(saved.get(saved.size() - 1).contains("违约金合计30,660元。我再核对一下。"), saved.toString());
        assertEquals(saved.get(0), saved.get(saved.size() - 1), "the stored text stays as it was");
        assertEquals("", lateChargeTurn("empty-found", "违约金是多少", matterWith(true, "30660"), withTool, empty));
        // 前一段还没存过（口头说建好了、被纠正一轮），纠正后的那一轮又没有正文
        assertEquals(LATE_ZH + "（指：30,660元）", lateChargeTurn("empty-nudge", "新建一份催款函文件，再算一下违约金", matterWith(true),
                AiMessage.from("已新建文件《催款函》。违约金合计30,660元。"), empty));
    }

    /**
     * #3050 第七轮 B5：口头说建好了（被纠正一轮），纠正轮正文为空只调了工具（中间存了一次），最后一轮又空。
     * 第一轮那段已经流给律师看过，每一次存下的正文都要留着它。
     */
    @Test
    void textShownBeforeAClaimNudgeIsKeptThroughEmptyLaterRounds() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        String shownFirst = "已新建文件《催款函》。违约金合计30,660元。";
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        lateChargeTurn("keep-nudge", "新建一份催款函文件，再算一下违约金", matterWith(true),
                AiMessage.from(shownFirst), AiMessage.from(List.of(tool("calculate", "c"))), empty);
        assertShownTextKept(shownFirst);
        // 变体：纠正之后连着两轮都只调工具
        lateChargeTurn("keep-nudge-2", "新建一份催款函文件，再算一下违约金", matterWith(true),
                AiMessage.from(shownFirst), AiMessage.from(List.of(tool("calculate", "c1"))), AiMessage.from(List.of(tool("calculate", "c2"))), empty);
        assertShownTextKept(shownFirst);
    }

    private void assertShownTextKept(String shownFirst) {
        StringBuilder streamed = new StringBuilder();
        for (String e : sseEvents) if (e.startsWith("text_delta:")) streamed.append(cn.hutool.json.JSONUtil.parseObj(e.substring("text_delta:".length())).getStr("content", ""));
        assertTrue(streamed.toString().contains(shownFirst), "the first round was shown: " + streamed);
        var saved = mockingDetails(messageService).getInvocations().stream().filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class)).toList();
        assertFalse(saved.isEmpty());
        for (String s : saved) assertTrue(s.contains(shownFirst), "every save keeps what was shown: " + saved);
    }

    /** 不在项目里的对话：照样提醒，不提项目里的文件。 */
    @Test
    void aChatOutsideAMatterGetsTheNoticeWithoutMentioningProjectFiles() {
        orchestrator.matterAmounts = matterWith(true);
        var guard = new AgentOrchestrator.RunGuard("outside", "r", 0L);
        String note = org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "sourceNotice", "outside", (String) null, guard, "违约金合计2,265元。", false);
        assertEquals(NO_MATTER_ZH + "（指：2,265元）", note);
    }

    /** 律师自己写过的金额，AI 照着复述不提醒；更早对话里、已经不在上下文里的也算。AI 自己以前说的不算。 */
    @Test
    void anAmountTheLawyerWroteEarlierGetsNoNotice() {
        AiMessage answer = AiMessage.from("违约金合计2,265元。");
        for (String said : List.of("违约金2265元对吗", "违约金 ２，２６５ 元对吗", "违约金0.2265万元对吗"))
            assertEquals("", lateChargeTurn("own-" + said.hashCode(), said, matterWith(true), answer), said);
        when(messageService.listHistoryForAssembly(CONV)).thenReturn(List.of(new com.checkba.repository.ProjectAiMessageRepository.HistoryLine("USER", "对方认可违约金2265元")));
        assertEquals("", lateChargeTurn("own-earlier", "再说一遍", matterWith(true), answer));
        when(messageService.listHistoryForAssembly(CONV)).thenReturn(List.of(new com.checkba.repository.ProjectAiMessageRepository.HistoryLine("ASSISTANT", "违约金2265元")));
        assertEquals(LATE_ZH + "（指：2,265元）", lateChargeTurn("own-assistant", "再说一遍", matterWith(true), answer));
    }

    /** 文件里原样写着的金额，写法不同不误报。 */
    @Test
    void anAmountWrittenDifferentlyInTheFileGetsNoNotice() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        for (String file : List.of("违约金30000元", "违约金30,000.00元", "违约金３０，０００元", "违约金3万元", "违约金叁万元整", "违约金 30 000 元")) {
            when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(file, null, true));
            for (String said : List.of("合同约定违约金30,000元。", "合同约定违约金3万元。", "合同约定违约金３００００元。"))
                assertEquals("", lateChargeTurn("same-" + file.hashCode() + said.hashCode(), "违约金怎么约定的", matterWith(false),
                        AiMessage.from(List.of(tool("extract_file_text", "f"))), AiMessage.from(said)), file + " / " + said);
        }
    }

    /** 程序附上的文件清单、列目录工具的结果只有编号、名称和大小，不是金额的出处。 */
    @Test
    void fileListsAreNotASource() {
        AiMessage answer = AiMessage.from("违约金合计2,265元。");
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("甲.docx (id: 2265)", null, true));
        assertTrue(lateChargeTurn("list-tool", "违约金是多少", matterWith(true), AiMessage.from(List.of(tool("doc_list_project_files", "l"))), answer).startsWith(LATE_ZH));
        doAnswer(inv -> new ArrayList<ChatMessage>(List.of(UserMessage.from(inv.getArgument(2) + "\n<project_files>\n- 甲.docx（id=2265）\n</project_files>"))))
                .when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertTrue(lateChargeTurn("list-note", "违约金是多少", matterWith(true), answer).startsWith(LATE_ZH));
    }

    /** 律师自己说的、案件别的文件里有的，都不补；数是计算器算的，照补。 */
    @Test
    void aLateChargeWithASourceGetsNoNotice() {
        AiMessage answer = AiMessage.from("违约金合计2,265元。");
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("违约金 2,265 元", null, true));
        assertTrue(lateChargeTurn("src-calc", "欠租情况怎么样", matterWith(true), AiMessage.from(List.of(tool("calculate", "c"))), answer).contains(LATE_ZH));
        assertFalse(lateChargeTurn("src-matter", "欠租情况怎么样", matterWith(true, "2265"), answer).contains(LATE_ZH));
        assertFalse(lateChargeTurn("src-said", "对方认可违约金2265元，写一句回复", matterWith(true), answer).contains(LATE_ZH));
    }

    private static final String LAW_ZH = "未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。";

    private static final String LAW_UNFINISHED_ZH = "这次没能核对完法条出处，引用前请自行核实。";
    private static final String LAW_UNFINISHED_EN = "The sources of the cited legal provisions could not be fully checked this time. Please verify them yourself before relying on them.";

    /** 同 lateChargeTurn，法条账本也清掉；提醒绝不在正文与正文增量里。 */
    private String lawTurn(String key, String said, com.checkba.service.assignment.MatterAmounts matter, AiMessage... replies) {
        var ledger = FileReadLedger.legal(CONV);
        if (ledger != null) {
            ledger.given().clear();
            ledger.own().clear();
            ledger.written().clear();
        }
        String shown = lateChargeTurn(key, said, matter, replies);
        for (String e : sseEvents) if (!e.startsWith("bubble_end:")) assertFalse(e.contains("没有找到出处") || e.contains("no source was found") || e.contains(LAW_UNFINISHED_ZH) || e.contains(LAW_UNFINISHED_EN), e);
        for (var i : mockingDetails(messageService).getInvocations()) if (i.getMethod().getName().equals("upsertAssistantMessage"))
            assertFalse(i.getArgument(4, String.class).contains("没有找到出处") || i.getArgument(4, String.class).contains(LAW_UNFINISHED_ZH)
                    || i.getArgument(4, String.class).contains(LAW_UNFINISHED_EN), "never part of the answer");
        return shown;
    }

    private static com.checkba.service.assignment.MatterAmounts matterSaying(Long file, String text) {
        var matter = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(matter.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new com.checkba.service.assignment.MatterAmounts.Found(
                new java.util.TreeSet<>(), true, Map.of(file, LegalSourceCheck.collect(text, false)), true));
        return matter;
    }

    /** dev-board#2969：法条、利率没有出处时另给一句，正文一字不动；案件文件里有的不说；没查完、查文件出错只说没核对完，不点名；与违约金那句并存。 */
    @Test
    void anArticleOrRateWithoutASourceGetsANote() {
        String said = "违约金会不会被调低";
        AiMessage answer = AiMessage.from("按《民法典》第585条可以酌减，上限约年利率24%。");
        assertEquals(LAW_ZH + "（《民法典》第585条、年利率24%）", lawTurn("law-none", said, matterWith(true), answer));
        assertTrue(mockingDetails(messageService).getInvocations().stream().filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .anyMatch(i -> i.getArgument(4, String.class).contains("按《民法典》第585条可以酌减，上限约年利率24%。")), "the answer is kept as written");
        assertEquals("", lawTurn("law-matter", said, matterSaying(5L, "《民法典》第五百八十五条；年利率24%"), answer), "a file nobody opened");
        assertEquals(LAW_UNFINISHED_ZH, lawTurn("law-unclear", said, matterWith(false), answer));
        var broken = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(broken.of(any(), any(), anyBoolean(), anyBoolean())).thenThrow(new IllegalStateException("disk"));
        assertEquals(LAW_UNFINISHED_ZH, lawTurn("law-broken", said, broken, answer));
        assertEquals(LAW_ZH + "（《民法典》第585条）", lawTurn("law-said", "按《民法典》第585条、年利率24%写一句", matterWith(true), answer), "a rate the lawyer gave counts, an article they only named does not");
        assertEquals(LATE_ZH + "（指：2,265元）\n" + LAW_ZH + "（《民法典》第585条）", lawTurn("law-both", said, matterWith(true), AiMessage.from("违约金合计2,265元。《民法典》第585条允许酌减。")));
        assertTrue(lawTurn("law-en", "can it be reduced", matterWith(true), AiMessage.from("Under Article 585 of the Civil Code it can be reduced."))
                .startsWith("Not verified: no source was found"));
        assertEquals("", lawTurn("law-json", said, matterWith(true), AiMessage.from("{\"basis\":\"《民法典》第585条\"}")));
    }

    private String lastSavedAnswer() {
        var saves = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage")).toList();
        return saves.get(saves.size() - 1).getArgument(4, String.class);
    }

    /**
     * #3050 第五轮 B3：只是没查的带条号引用交给回答下方的出处提醒；出处提醒真点了名的，正文不再说一遍；
     * 没核对完的，也由那一行说，正文不补；交办由回报最前面那一行说（AssignmentEngine），正文补了会写进草稿文件。
     */
    @Test
    void anUnverifiedArticleIsLeftToTheLineUnderTheAnswerOrTheReport() {
        String said = "违约金会不会被调低";
        AiMessage answer = AiMessage.from("按《民法典》第585条可以酌减。");
        assertEquals(LAW_ZH + "（《民法典》第585条）", lawTurn("b3-named", said, matterWith(true), answer));
        assertFalse(lastSavedAnswer().contains("未核实"), "the source note names it: " + lastSavedAnswer());

        assertEquals(LAW_UNFINISHED_ZH, lawTurn("b3-unclear", said, matterWith(false), answer));
        assertFalse(lastSavedAnswer().contains("未核实"), "the line under the answer says it: " + lastSavedAnswer());

        when(messageService.conversationScopeOf(CONV)).thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);
        try {
            lawTurn("b3-assignment", said, matterWith(true), answer);
            assertTrue(lastSavedAnswer().contains("按《民法典》第585条可以酌减。"), lastSavedAnswer());
            assertFalse(lastSavedAnswer().contains("未核实"), "the report says it; anything added here would reach the draft: " + lastSavedAnswer());
        } finally {
            FileReadLedger.forget(CONV); // the assignment run armed the shared ledger for CONV
        }
    }

    /** #3050 第六轮：查文件出错时法条一条都没拿定，下方那一行说没核对完，正文不补。 */
    @Test
    void anArticleGetsTheUnfinishedLineWhenCheckingTheFilesFails() {
        var matter = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(matter.of(any(), any(), anyBoolean(), anyBoolean())).thenThrow(new IllegalStateException("files unreadable"));
        assertEquals(LAW_UNFINISHED_ZH, lawTurn("r6-catch", "违约金会不会被调低", matter, AiMessage.from("按《民法典》第585条可以酌减。")));
        assertFalse(lastSavedAnswer().contains("未核实"), lastSavedAnswer());
    }

    /** dev-board#3050：法条出处没核对完（文件没查完、出处账记满、核对出错）时下方照实说一句；没引条号、只有利率、这一条本轮已查到的不说。 */
    @Test
    void anUnfinishedCheckOfTheSourcesIsSaidUnderTheAnswer() throws Exception {
        String said = "违约金会不会被调低";
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        String found1082 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(found1082, null, true));
        AiMessage call1082 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("c1082").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}").build()));
        AiMessage zh = AiMessage.from("按《民法典》第585条可以酌减。"), en = AiMessage.from("Under Article 585 of the Civil Code it can be reduced.");
        AiMessage found = AiMessage.from("经核实，按《民法典》第1082条，女方怀孕期间男方不得提出离婚。");
        AiMessage mixed = AiMessage.from("按《民法典》第1082条，女方怀孕期间男方不得提出离婚；按《民法典》第585条可以酌减。");
        var broken = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(broken.of(any(), any(), anyBoolean(), anyBoolean())).thenThrow(new IllegalStateException("disk"));
        try {
            for (String state : List.of("files", "error", "full")) {
                var matter = state.equals("files") ? matterWith(false) : state.equals("error") ? broken : matterWith(true);
                if (state.equals("full")) {   // 一份份不同的材料记到满为止
                    FileReadLedger.arm(CONV);   // 记在用完能清掉的那本账上
                    for (int i = 1; i <= 2_000; i++)
                        FileReadLedger.noteLegal(CONV, null, LegalSourceCheck.collect("《民法典》第" + i + "条", false));
                    assertNull(FileReadLedger.legal(CONV), "the ledger is full");
                }
                assertEquals(LAW_UNFINISHED_ZH, lawTurn("uf-zh-" + state, said, matter, zh), state);
                assertFalse(lastSavedAnswer().contains("未核实"), state + ": " + lastSavedAnswer());
                assertEquals(LAW_UNFINISHED_EN, lawTurn("uf-en-" + state, "can it be reduced", matter, en), state);
                assertFalse(lastSavedAnswer().contains("nverified"), state + ": " + lastSavedAnswer());
                assertEquals(LAW_UNFINISHED_ZH, lawTurn("uf-mixed-" + state, said, matter, call1082, mixed), state);
                assertEquals("", lawTurn("uf-found-" + state, said, matter, call1082, found), state + ": this article was looked up");
                assertFalse(lastSavedAnswer().contains("未核实"), state + ": " + lastSavedAnswer());
                assertEquals("", lawTurn("uf-none-" + state, said, matter, AiMessage.from("可以先和对方协商付款安排。")), state);
                assertEquals("", lawTurn("uf-rate-" + state, said, matter, AiMessage.from("上限约年利率24%。")), state + ": no article cited");
            }
        } finally {
            FileReadLedger.forget(CONV);
        }
    }

    /** #3050 第六轮 B2：一大段案情加一句提问（617 字），端到端不算出处，第584条照样点名。 */
    @Test
    void aLongQuestionDoesNotExemptTheArticleEndToEnd() {
        String said = "双方于2026年签订买卖合同，履行过程中就损失范围发生争议。".repeat(20) + "请问《民法典》第584条是否适用？";
        String shown = lawTurn("r6-long", said, matterWith(true), AiMessage.from("按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。"));
        assertTrue(shown.contains("584") || lastSavedAnswer().contains("未核实"),
                "the lawyer only asked about it: shown=" + shown + " saved=" + lastSavedAnswer());
    }

    /** #3050 第六轮 B5：回答带法条又停下来问律师，停机前照样补「未核实」。 */
    @Test
    void anArticleInAnAnswerThatStopsToAskIsMarked() {
        lawTurn("r6-ask", "违约金会不会被调低", matterWith(true),
                AiMessage.from("按《民法典》第585条可以请求酌减。<question>要我继续按这一条分析本案吗？</question>"));
        assertTrue(lastSavedAnswer().contains("585") && lastSavedAnswer().contains("未核实"), "stopping to ask: " + lastSavedAnswer());
        assertTrue(lastSavedAnswer().contains("<question>"), "the question is kept: " + lastSavedAnswer());
    }

    /** #3050 第七轮 SF2：停下来问（反问、ask_user）时补的「未核实」只出现一次，流给律师的与存下的是同一段。 */
    @Test
    void theStopNoteAppearsOnceAndIsStreamedAsSaved() {
        lawTurn("r7-ask", "违约金会不会被调低", matterWith(true),
                AiMessage.from("按《民法典》第585条可以请求酌减。<question>要我继续按这一条分析本案吗？</question>"));
        assertStopNoteOnce();
        when(tools.isReadOnlyTool("ask_user")).thenReturn(true);
        when(tools.execute(eq("ask_user"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        String args = cn.hutool.json.JSONUtil.createObj().set("question", "要我继续按这一条分析本案吗？")
                .set("options", List.of(Map.of("label", "继续", "description", ""), Map.of("label", "先不", "description", ""))).toString();
        lawTurn("r7-ask-user", "违约金会不会被调低", matterWith(true), AiMessage.from("按《民法典》第585条可以请求酌减。",
                List.of(ToolExecutionRequest.builder().id("q").name("ask_user").arguments(args).build())));
        assertStopNoteOnce();
    }

    private void assertStopNoteOnce() {
        String saved = lastSavedAnswer();
        assertTrue(saved.contains("585"), saved);
        assertEquals(1, saved.split("未核实", -1).length - 1, "the note appears exactly once: " + saved);
        StringBuilder streamed = new StringBuilder();
        for (String e : sseEvents) if (e.startsWith("text_delta:")) streamed.append(cn.hutool.json.JSONUtil.parseObj(e.substring("text_delta:".length())).getStr("content", ""));
        assertEquals(1, streamed.toString().split("未核实", -1).length - 1, "the note is streamed once: " + streamed);
        // 工具过程块流出时与落库时的标签排法不同（流式先收 </process> 再发结果），这里只比过程块之外律师读到的文字
        assertEquals(outsideProcess(saved), outsideProcess(streamed.toString()), "what the lawyer saw is what was stored");
    }

    private static String outsideProcess(String text) {
        return text.replaceAll("(?s)<process\\b.*?</process>", "").replaceAll("(?s)<tool_output\\b.*?</tool_output>", "").replaceAll("\\s+", " ").strip();
    }

    /** 法宝检索（search_article）真实回执里一条记录的形状，见 pkulaw/2026-11/search_article.raw。 */
    private static final String SEARCH_RECORD_585 = "{\n  \"gid\": \"aa00daaeb5a4fe4ebdfb\",\n  \"law_title\": \"中华人民共和国民法典\",\n  \"article_content\": \"第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。\",\n  \"article_number\": \"585.0\",\n  \"article_label\": \"第五百八十五条\"\n}";

    /** #3050 第六轮复核：法条写在前面一段（之后调了工具），最后一轮没有正文：照样告诉律师这一条没核实。 */
    @Test
    void anArticleFollowedByAnEmptyLastRoundIsMarked() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        AiMessage withTool = AiMessage.from("按《民法典》第585条可以酌减。我再核对一下。", List.of(tool("calculate", "c")));
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        String shown = lawTurn("r6-empty-last", "违约金会不会被调低", matterWith(true), withTool, empty);
        assertTrue(shown.contains("585") || (lastSavedAnswer().contains("585") && lastSavedAnswer().contains("未核实")),
                "empty last round: shown=" + shown + " saved=" + lastSavedAnswer());
    }

    private static final String CIVIL_47_TEXT = "《中华人民共和国民法典》第四十七条　对同一自然人，有的利害关系人申请宣告死亡，"
            + "有的利害关系人申请宣告失踪，符合本法规定的宣告死亡条件的，人民法院应当宣告死亡。";

    /** 先查到《民法典》第47条，回答里的 {@code answer} 停在反问或最后一轮为空时存下的正文（#3050 r13 必改 1）。 */
    private String savedAfterCivil47Lookup(String key, String answer, boolean emptyLastRound) {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(CIVIL_47_TEXT, null, true));
        AiMessage call = AiMessage.from(List.of(ToolExecutionRequest.builder().id("g").name("get_law_article")
                .arguments("{\"title\":\"民法典\",\"number\":\"47\"}").build()));
        if (emptyLastRound) {
            lawTurn(key, "Is the director liable?", matterWith(true), call,
                    AiMessage.from(answer + " Let me check once more.", List.of(tool("calculate", "c"))),
                    AiMessage.from(List.of(tool("final", "f"))));
        } else {
            lawTurn(key, "Is the director liable?", matterWith(true), call,
                    AiMessage.from(answer + "<question>Shall I draft the notice?</question>"));
        }
        return lastSavedAnswer();
    }

    private static boolean marksUnverified(String saved) {
        return saved.contains("未核实") || saved.contains("Unverified");
    }

    /** #3050 r13 必改 1：查到的是《民法典》第47条，回答引的是没收录的英文法名「Companies Act」第47条，停在反问时照样补「未核实」。 */
    @Test
    void anUnlistedEnglishLawAfterAChineseLookupIsMarkedWhenStoppingOnAQuestion() {
        String saved = savedAfterCivil47Lookup("r13-q", "Under Article 47 of the Companies Act, the director is liable.", false);
        assertTrue(marksUnverified(saved), "question stop: " + saved);
    }

    /** #3050 r13 必改 1：同上，最后一轮没有正文。 */
    @Test
    void anUnlistedEnglishLawAfterAChineseLookupIsMarkedWhenTheLastRoundIsEmpty() {
        String saved = savedAfterCivil47Lookup("r13-empty", "Under Article 47 of the Companies Act, the director is liable.", true);
        assertTrue(marksUnverified(saved), "empty last round: " + saved);
    }

    /** #3050 r13 反向：收录了的中英文名（Civil Code / 中华人民共和国民法典）对上的就是同一部，不误标。 */
    @Test
    void listedNamesOfTheLookedUpLawAreStillTheSameLaw() {
        assertTrue(LegalSourceCheck.sameLaw(LegalSourceCheck.norm("Civil Code"), LegalSourceCheck.norm("民法典")));
        assertTrue(LegalSourceCheck.sameLaw(LegalSourceCheck.norm("中华人民共和国民法典"), LegalSourceCheck.norm("民法典")));
        assertFalse(LegalSourceCheck.sameLaw(LegalSourceCheck.norm("Companies Act"), LegalSourceCheck.norm("民法典")));
        for (boolean empty : List.of(false, true)) {
            String en = savedAfterCivil47Lookup("r13-civil-en-" + empty, "Under Article 47 of the Civil Code, the court shall declare death.", empty);
            assertFalse(marksUnverified(en), "Civil Code is the looked-up law (empty=" + empty + "): " + en);
            String zh = savedAfterCivil47Lookup("r13-civil-zh-" + empty, "按《中华人民共和国民法典》第47条，法院应当宣告死亡。", empty);
            assertFalse(marksUnverified(zh), "民法典 is the looked-up law (empty=" + empty + "): " + zh);
        }
    }

    /**
     * #3050：最后一轮没有正文，文档逐字写入又没写完整（只补了写入说明）：前面一段的金额、法条照样要查，
     * 写入说明、「未核实」、出处提醒三样都在，各只出现一次。
     */
    @Test
    void anEmptyLastRoundWithAnUnfinishedDocumentWriteStillChecksEarlierAmountsAndArticles() {
        var bridge = (EditorBridgeService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "editorBridgeService");
        when(bridge.streamWriteOutcome(any())).thenReturn(EditorBridgeService.StreamWrite.INCOMPLETE);
        try {
            when(tools.isReadOnlyTool(any())).thenReturn(true);
            when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
            AiMessage withTool = AiMessage.from("按《民法典》第585条，逾期违约金约2,265元。我再核对一下。", List.of(tool("calculate", "c")));
            AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
            String shown = lawTurn("empty-last-write-note", "违约金会不会被调低", matterWith(true), withTool, empty);
            String writeNote = "这次生成的正文没有完整写进文档，请打开文档核对，缺少的部分需要重新生成。";
            String saved = lastSavedAnswer();
            assertTrue(shown.contains(LATE_ZH), "source notice under the answer: " + shown);
            assertTrue(saved.contains("\n\n" + writeNote), "write note saved: " + saved);
            assertTrue(saved.contains("未核实"), "unverified article marked: " + saved);
            assertEquals(1, saved.split("\n\n" + writeNote, -1).length - 1, "write note once: " + saved);
            assertEquals(1, saved.split("未核实", -1).length - 1, "未核实 once: " + saved);
            String streamed = String.join("", sseEvents.stream().filter(e -> e.startsWith("text_delta:")).toList());
            assertEquals(1, streamed.split("未核实", -1).length - 1, "未核实 streamed once: " + streamed);
            assertEquals(1, sseEvents.stream().filter(e -> e.startsWith("bubble_end:") && e.contains("amountNote")).count(), "source notice once");
            assertEquals(1, mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .filter(i -> i.getArgument(4, String.class).contains("未核实")).count(), "saved with the notice once");
        } finally {
            when(bridge.streamWriteOutcome(any())).thenReturn(null);
        }
    }

    @Test
    void anArticleReadThisTurnHasASource() {
        String said = "违约金会不会被调低", text = "《民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        AiMessage answer = AiMessage.from("按《民法典》第585条可以酌减。");
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(text, null, true));
        assertEquals("", lawTurn("law-extract_file_text", said, matterWith(true), AiMessage.from(List.of(tool("extract_file_text", "s"))), answer), "extract_file_text");
        // law_search 的输入改成法宝检索真实回执的逐条记录形状（search_article.raw）：检索结果里的自由文本条文不算出处（#3050 第八轮 B2）
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(SEARCH_RECORD_585, null, true));
        assertEquals("", lawTurn("law-law_search", said, matterWith(true), AiMessage.from(List.of(tool("law_search", "s"))), answer), "law_search");
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(text, null, true));
        for (String none : List.of("search_web", "browse_url", "memory_read")) assertTrue(lawTurn("law-" + none, said, matterWith(true), AiMessage.from(List.of(tool(none, "s"))), answer).startsWith(LAW_ZH), none);
        AiMessage official = AiMessage.from(List.of(ToolExecutionRequest.builder().id("o").name("browse_url").arguments("{\"url\":\"https://flk.npc.gov.cn/a\"}").build()));
        assertEquals("", lawTurn("law-official", said, matterWith(true), official, answer));
        // #3050 第六轮 B1：只回条号、没有条文正文的结果不算出处
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("《民法典》第五百八十五条", null, true));
        assertTrue(lawTurn("law-number-only", said, matterWith(true), AiMessage.from(List.of(tool("law_search", "s"))), answer).startsWith(LAW_ZH));
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(text, null, true));
        system("rules <active_document name=\"合同.docx\"><![CDATA[依照《民法典》第五百八十五条]]></active_document>");
        assertEquals("", lawTurn("law-open", said, matterWith(true), answer));
    }

    /** PR #2872 复核必改：余额用完、没登录、登录失效时，get_law_article 没查到法条，回答未标或写「经核实」必须补一轮，且不算出处、本轮下线法宝工具。 */
    @Test
    void blockedAccountGetLawArticleTriggersCorrectionRoundAndDisablesPkulawTools() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.getAllSpecifications(any(), any())).thenReturn(
                List.of("get_law_article", "law_search", "search_web").stream()
                        .map(name -> ToolSpecification.builder().name(name).description(name).build()).toList());
        String args = "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
        AiMessage call = AiMessage.from(List.of(ToolExecutionRequest.builder().id("g").name("get_law_article").arguments(args).build()));

        int n = 0;
        for (var kind : List.of(com.checkba.service.platform.GatewayException.Kind.NO_CREDITS,
                com.checkba.service.platform.GatewayException.Kind.NOT_CONNECTED,
                com.checkba.service.platform.GatewayException.Kind.UNAUTHORIZED)) {
            var channel = mock(com.checkba.service.legal.PkulawChannel.class);
            when(channel.callTool(anyString(), anyString(), anyMap()))
                    .thenThrow(new com.checkba.service.platform.GatewayException(kind, "synthetic"));
            ToolRegistry realRegistry = new ToolRegistry(
                    List.of(new com.checkba.service.ai.tools.LegalTools(null, channel, null)),
                    new PluginService(), new ClientCapabilityService());
            org.springframework.test.util.ReflectionTestUtils.setField(realRegistry, "sseEmitterService", mock(SseEmitterService.class));
            realRegistry.init();
            ToolRegistry.ToolResult realResult = realRegistry.execute("get_law_article", args, new com.checkba.service.ai.tools.ToolContext(1L, "blocked-real", 7L, null));
            when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(realResult);

            for (String draft : List.of(
                    "按《民法典》第585条可以酌减。",
                    "经核实，按《民法典》第585条可以酌减。",
                    "经核实，按《民法典》第585条可以酌减（其他条文未核实）。")) {
                int reqBefore = modelRequests.size();
                int offeredBefore = modelToolNames.size();
                String note = lawTurn("blocked-" + kind.name() + "-" + n++, "违约金会不会被调低", matterWith(true),
                        call, AiMessage.from(draft), AiMessage.from("补充说明：《民法典》第585条未核实。"));
                assertEquals(3, modelRequests.size() - reqBefore,
                        "余额/登录受阻后回答「" + draft + "」必须触发补标一轮（kind=" + kind + "）");
                assertTrue(modelRequests.get(modelRequests.size() - 1).stream()
                        .anyMatch(m -> m instanceof UserMessage && text(m).contains("未核实")),
                        "补标提醒应注入模型上下文（kind=" + kind + "）");
                List<String> afterCallOffered = modelToolNames.get(offeredBefore + 1);
                assertFalse(afterCallOffered.contains("get_law_article"),
                        "受阻后本轮不应再下发 get_law_article: " + afterCallOffered);
                assertFalse(afterCallOffered.contains("law_search"),
                        "受阻后本轮不应再下发 law_search: " + afterCallOffered);
                // 即使模型在补标轮之后原答案没标，账本里也不能把没查到的条文当出处
                assertTrue(FileReadLedger.legal(CONV) != null
                        && LegalSourceCheck.find("按《民法典》第585条可以酌减。").stream()
                                .noneMatch(i -> LegalSourceCheck.known(i, FileReadLedger.legal(CONV), Map.of())),
                        "没查到的条文不能记成出处（kind=" + kind + "）");
                assertNotNull(note);
            }
        }

        // 对照：正常查到时不补一轮、不误标
        when(tools.execute(eq("get_law_article"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("《中华人民共和国民法典》第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。", null, true)); // #2924 r11 BLOCKING 1：回执带法名才算出处
        int reqBefore = modelRequests.size();
        String okNote = lawTurn("blocked-normal", "违约金会不会被调低", matterWith(true),
                call, AiMessage.from("按《民法典》第585条可以酌减。"));
        assertEquals(2, modelRequests.size() - reqBefore, "正常查到不应触发补标轮");
        assertEquals("", okNote, "正常查到不应误标未核实");
    }

    /** PR #2872 追加复核：一开始就没登录时法宝工具整组隐藏，一次查询也没发生，凭记忆引用法条（含「经核实」/英文）必须标未核实并说明原因；没引法条、文件已有或正常查到不误标。 */
    @Test
    void notSignedInHiddenPkulawToolsRequireUnverifiedAndLoginReasonInZhAndEn() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.unusableToolNames()).thenReturn(com.checkba.service.ai.tools.LegalTools.pkulawToolNames());

        // 1. 中文：凭记忆写「经核实」且补标轮拒绝配合 -> 触发补标轮，且服务端 3.7 兜底附「未核实」并说明未登录
        int reqBefore = modelRequests.size();
        lawTurn("hidden-zh-refuse", "违约金约定过高能不能调低", matterWith(true),
                AiMessage.from("经核实，按《民法典》第585条可以请求法院酌减。"),
                AiMessage.from("维持上述结论。"));
        assertEquals(2, modelRequests.size() - reqBefore, "未登录隐藏法宝工具时引用法条必须触发补标一轮");
        assertTrue(modelRequests.get(modelRequests.size() - 1).stream()
                        .anyMatch(m -> m instanceof UserMessage && text(m).contains("未登录") && text(m).contains("未核实")),
                "补标提醒应说明未登录原因并要求标未核实");
        String zhSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(zhSaved.contains("未核实") && zhSaved.contains("未登录"),
                "模型拒不补标时服务端必须兜底附未核实及未登录原因，实际：" + zhSaved);

        // 2. 英文：凭记忆引用法条且写 Verified，补标轮拒绝配合 -> 触发补标轮，且服务端兜底附英文 Unverified + not signed in
        reqBefore = modelRequests.size();
        lawTurn("hidden-en-refuse", "Can liquidated damages be reduced?", matterWith(true),
                AiMessage.from("Verified: under Article 585 of the Civil Code, excessive liquidated damages may be reduced."),
                AiMessage.from("Keeping the answer above."));
        assertEquals(2, modelRequests.size() - reqBefore, "English answer citing statute while not signed in must trigger corrective round");
        String enSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(enSaved.toLowerCase(java.util.Locale.ROOT).contains("unverified")
                        && enSaved.toLowerCase(java.util.Locale.ROOT).contains("not signed in"),
                "English fallback notice must mark unverified and explain not signed in, got: " + enSaved);

        // 3. 中文：模型首轮自己标了「未核实」但没说明原因是没登录 -> 服务端兜底补明未登录原因（不靠模型自己说）
        lawTurn("hidden-zh-no-reason", "违约金约定过高能不能调低", matterWith(true),
                AiMessage.from("按《民法典》第585条（未核实），可以请求法院酌减。"));
        String zhNoReasonSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(zhNoReasonSaved.contains("未核实") && zhNoReasonSaved.contains("未登录"),
                "只标未核实但没说未登录原因时，服务端应补明原因，实际：" + zhNoReasonSaved);

        // 4. 边界：未登录但回答未引用具体法条（含合同条款）-> 不触发补标轮、不附未核实
        reqBefore = modelRequests.size();
        lawTurn("hidden-no-statute-zh", "合同里怎么约定的", matterWith(true),
                AiMessage.from("合同第三条约定交货期限为十日，如逾期应承担违约责任。"));
        assertEquals(1, modelRequests.size() - reqBefore, "未引用法条不应触发补标轮");
        String noStatuteZh = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertFalse(noStatuteZh.contains("未核实") || noStatuteZh.contains("未登录"), noStatuteZh);

        reqBefore = modelRequests.size();
        lawTurn("hidden-no-statute-en", "What does the contract say?", matterWith(true),
                AiMessage.from("Article 3 of the Agreement sets a 10-day delivery period."));
        assertEquals(1, modelRequests.size() - reqBefore, "Contract clause in English should not trigger corrective round");
        String noStatuteEn = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertFalse(noStatuteEn.toLowerCase(java.util.Locale.ROOT).contains("unverified"), noStatuteEn);

        // 5. 边界：未登录但条文在用户已打开的文件里（且未声称经核实）-> 不误标
        system("rules <active_document name=\"合同.docx\"><![CDATA[依照《民法典》第五百八十五条处理]]></active_document>");
        reqBefore = modelRequests.size();
        lawTurn("hidden-in-file", "合同里引用了哪条", matterWith(true),
                AiMessage.from("根据合同.docx，双方约定依照《民法典》第585条处理。"));
        assertEquals(1, modelRequests.size() - reqBefore, "用户文件里已有的条文不应误标");
        String inFileSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertFalse(inFileSaved.contains("未核实"), inFileSaved);
        system("system");

        // 6. 边界：已登录且正常查到 -> 不触发补标轮、不误标
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        when(tools.execute(eq("get_law_article"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("《中华人民共和国民法典》第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。", null, true)); // #2924 r11 BLOCKING 1：回执带法名才算出处
        AiMessage call = AiMessage.from(List.of(ToolExecutionRequest.builder().id("g").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}").build()));
        reqBefore = modelRequests.size();
        String okNote = lawTurn("signed-in-ok", "违约金能调低吗", matterWith(true),
                call, AiMessage.from("按《民法典》第585条可以请求法院酌减。"));
        assertEquals(2, modelRequests.size() - reqBefore, "已登录正常查到不应触发补标轮");
        assertEquals("", okNote, "已登录正常查到不应误标");
    }

    /** PR #2872 发布负责人追加：没登录且一次法规查询也没成功时，写「经核实/已查证/经查询/Verified」即使未引具体法条也须标未核实；查成功过的与说案卷文件的不误标。 */
    @Test
    void verificationClaimWithoutStatuteCitationRequiresUnverifiedWhenNoLawLookupSucceeded() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.unusableToolNames()).thenReturn(com.checkba.service.ai.tools.LegalTools.pkulawToolNames());

        // 1. 中文无条号但写「经核实」「已查证」「经查询」-> 必须补标，模型拒不补标时服务端兜底标未核实并说明未登录
        for (String claim : List.of(
                "经核实，违约金过高可以请求法院酌减。",
                "已查证，根据现行法律规定，逾期利息不得超过法定上限。",
                "经查询，该约定在现行法下无效。",
                "经核实，可以支持。")) {
            int reqBefore = modelRequests.size();
            lawTurn("claim-zh-" + claim.hashCode(), "违约金约定过高怎么办", matterWith(true),
                    AiMessage.from(claim), AiMessage.from("维持上述结论。"));
            assertEquals(2, modelRequests.size() - reqBefore, "无条号但写「" + claim + "」必须触发补标一轮");
            String saved = mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .map(i -> i.getArgument(4, String.class))
                    .reduce((a, b) -> b).orElse("");
            assertTrue(saved.contains("未核实") && saved.contains("未登录"),
                    "无条号但写「" + claim + "」服务端必须兜底标未核实并说明未登录，实际：" + saved);
        }

        // 2. 英文无条号但写 Verified / I have verified -> 必须补标并兜底英文 Unverified + not signed in
        for (String claim : List.of(
                "Verified: under Chinese law, excessive liquidated damages may be reduced.",
                "I have checked and confirmed that the court may reduce the penalty.")) {
            int reqBefore = modelRequests.size();
            lawTurn("claim-en-" + claim.hashCode(), "Can liquidated damages be reduced?", matterWith(true),
                    AiMessage.from(claim), AiMessage.from("No changes."));
            assertEquals(2, modelRequests.size() - reqBefore, "English claim without article must trigger corrective round: " + claim);
            String saved = mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .map(i -> i.getArgument(4, String.class))
                    .reduce((a, b) -> b).orElse("");
            assertTrue(saved.toLowerCase(java.util.Locale.ROOT).contains("unverified")
                            && saved.toLowerCase(java.util.Locale.ROOT).contains("not signed in"),
                    "English claim fallback must include unverified + not signed in: " + saved);
        }

        // 3. 反例（说的是案卷文件/合同原件/工商信息，不是法律依据）-> 不能误标
        for (String other : List.of(
                "经核对案卷文件，甲方已于3月5日签收。",
                "经核实合同原件，交货期约定为15日。",
                "经查询企查查工商信息，该公司注册资本为1000万元。",
                "I verified the case files and confirmed the contract was signed on March 5.",
                "After checking the company registry, the registered capital is 10M.")) {
            int reqBefore = modelRequests.size();
            lawTurn("claim-other-" + other.hashCode(), "帮我核对一下材料", matterWith(true), AiMessage.from(other));
            assertEquals(1, modelRequests.size() - reqBefore, "核对非法律依据事项不应触发补标轮：" + other);
            String saved = mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .map(i -> i.getArgument(4, String.class))
                    .reduce((a, b) -> b).orElse("");
            assertFalse(saved.contains("未核实") || saved.toLowerCase(java.util.Locale.ROOT).contains("unverified"),
                    "核对非法律依据事项不应误标：" + saved);
        }

        // 4. 反例（已登录且本轮法规查询成功过）-> 写「经核实」/ Verified 不能误标
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        when(tools.execute(eq("law_search"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当支付一定数额的违约金。", null, true));
        AiMessage searchCall = AiMessage.from(List.of(ToolExecutionRequest.builder().id("s").name("law_search")
                .arguments("{\"query\":\"违约金过高酌减\"}").build()));
        int reqBefore = modelRequests.size();
        lawTurn("claim-after-success-zh", "违约金过高怎么办", matterWith(true),
                searchCall, AiMessage.from("经核实，根据现行法律规定，违约金过高可以请求法院酌减。"));
        assertEquals(2, modelRequests.size() - reqBefore, "查成功过后写经核实不应触发补标轮");
        String afterSuccessZh = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertFalse(afterSuccessZh.contains("未核实"), afterSuccessZh);

        reqBefore = modelRequests.size();
        lawTurn("claim-after-success-en", "Can liquidated damages be reduced?", matterWith(true),
                searchCall, AiMessage.from("Verified: under Chinese law, excessive liquidated damages may be reduced."));
        assertEquals(2, modelRequests.size() - reqBefore, "English Verified after successful lookup must not trigger corrective round");
        String afterSuccessEn = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertFalse(afterSuccessEn.toLowerCase(java.util.Locale.ROOT).contains("unverified"), afterSuccessEn);
    }

    /** PR #2872 复核三条 + dev-board#3071 + #2881 三项边界（桌面端，用录好的法宝回复实跑）。 */
    @Test
    void followUpReviewItemsAndUnqueriedArticlesOnDesktopWithRecordedPkulawReplies() throws Exception {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        String found1082 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        String notFound9999 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article_notfound.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");

        // 1. 查无之后只写「经核实」不带条号 -> 必须补标并兜底未核实
        AiMessage call9999 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("nf").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}").build()));
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(notFound9999, null, true));
        int reqBefore = modelRequests.size();
        lawTurn("nf-claim-only", "请查民法典第9999条", matterWith(true),
                call9999, AiMessage.from("经核实，可以支持。"), AiMessage.from("维持上述结论。"));
        assertEquals(3, modelRequests.size() - reqBefore, "查无后写经核实必须触发补标一轮");
        String nfSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(nfSaved.contains("未核实"), "查无后拒不补标应由服务端兜底未核实：" + nfSaved);

        // 2. 几条里只有一部分查到（录好的1082成功，584失败）-> 只点名 584，不把 1082 算进去
        AiMessage call1082 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("ok1082").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}").build()));
        AiMessage call584 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("fail584").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}").build()));
        when(tools.execute(eq("get_law_article"), any(), any())).thenAnswer(inv -> {
            String a = inv.getArgument(1, String.class);
            if (a.contains("1082")) return new ToolRegistry.ToolResult(found1082, null, true);
            return new ToolRegistry.ToolResult("Error: " + com.checkba.service.ai.tools.LegalTools.VENDOR_UNAVAILABLE_MARKER + " 暂不可用", null, false);
        });
        reqBefore = modelRequests.size();
        lawTurn("partial-fail", "查1082和584", matterWith(true),
                call1082, call584,
                AiMessage.from("《民法典》第1082条保护孕期女方；《民法典》第584条规定损失赔偿范围。"),
                AiMessage.from("维持上述结论。"));
        assertEquals(4, modelRequests.size() - reqBefore, "部分失败应触发补标轮");
        String partialSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(partialSaved.contains("未核实") && partialSaved.contains("584"), partialSaved);
        assertFalse(partialSaved.substring(partialSaved.lastIndexOf("未核实")).contains("1082"), "兜底不能把已查到的1082算进去：" + partialSaved);

        // 3. dev-board#3071：完全没查的法条（单条/多条/带法名/不带法名）一律标未核实并点名，已查到的不标；合同条款不误标
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(found1082, null, true));
        // 3a. 多条并列：1082 查了、585 没查，不带「经核实」-> amountNote 只点名 585，不点名 1082
        String notePartialUnqueried = lawTurn("unqueried-partial", "离婚与违约金", matterWith(true),
                call1082, AiMessage.from("《民法典》第1082条保护孕期女方；《民法典》第585条允许酌减违约金。"));
        assertTrue(notePartialUnqueried.contains("未核实") && notePartialUnqueried.contains("585"), notePartialUnqueried);
        assertFalse(notePartialUnqueried.contains("1082"), "已查到的1082不应标：" + notePartialUnqueried);

        // 3b. 多条并列、开头带「经核实」：1082 查了、585 没查 -> 补标与兜底只点名 585，不点名 1082
        reqBefore = modelRequests.size();
        lawTurn("unqueried-partial-verified-claim", "离婚与违约金", matterWith(true),
                call1082,
                AiMessage.from("经核实，《民法典》第1082条保护孕期女方；《民法典》第585条允许酌减违约金。"),
                AiMessage.from("维持上述结论。"));
        assertEquals(3, modelRequests.size() - reqBefore, "写经核实但漏查585必须触发补标");
        String claimPartialSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(claimPartialSaved.contains("未核实") && claimPartialSaved.substring(claimPartialSaved.lastIndexOf("未核实")).contains("585"), claimPartialSaved);
        assertFalse(claimPartialSaved.substring(claimPartialSaved.lastIndexOf("未核实")).contains("1082"), claimPartialSaved);

        // 3c. 不带法名的裸条号（中英文），没去查 -> 标未核实并点名
        String bareZhNote = lawTurn("unqueried-bare-zh", "违约金条款能改吗", matterWith(true),
                AiMessage.from("按第585条，违约金条款可以请求酌减。"));
        assertTrue(bareZhNote.contains("未核实") && bareZhNote.contains("第585条"), bareZhNote);
        String bareEnNote = lawTurn("unqueried-bare-en", "Can it be reduced?", matterWith(true),
                AiMessage.from("Under Article 585, excessive liquidated damages can be reduced."));
        assertTrue(bareEnNote.toLowerCase(java.util.Locale.ROOT).contains("not verified") && bareEnNote.contains("Article 585"), bareEnNote);

        // 3d. #2881 检查 B：584 正文里偶然提到第五百八十五条，但查 585 失败 -> 585 必须标未核实，584 不标
        when(tools.execute(eq("get_law_article"), any(), any())).thenAnswer(inv -> {
            String a = inv.getArgument(1, String.class);
            // #2924 r11 BLOCKING 1：输入补上回执里这一条的法名抬头（真实回执 get_article.raw 就带），断言不变
            if (a.contains("584")) return new ToolRegistry.ToolResult("《中华人民共和国民法典》第五百八十四条 损失赔偿额应当相当于因违约所造成的损失（参见第五百八十五条）。", null, true);
            return new ToolRegistry.ToolResult("Error: " + com.checkba.service.ai.tools.LegalTools.VENDOR_UNAVAILABLE_MARKER + " 暂不可用", null, false);
        });
        AiMessage call585 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("fail585").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}").build()));
        lawTurn("incidental-ref-failed", "查584和585", matterWith(true),
                call584, call585,
                AiMessage.from("按《民法典》第584条赔偿损失，按《民法典》第585条酌减违约金。"),
                AiMessage.from("维持上述结论。"));
        String incidentalSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(incidentalSaved.contains("未核实") && incidentalSaved.substring(incidentalSaved.lastIndexOf("未核实")).contains("585"), incidentalSaved);
        assertFalse(incidentalSaved.substring(incidentalSaved.lastIndexOf("未核实")).contains("584"), incidentalSaved);

        // 4. 复核条目 3：法宝工具在、没去查也没失败，写「经核实」+法律结论须标；复核人 6 条反例不标
        reqBefore = modelRequests.size();
        lawTurn("offered-never-called-pos", "违约金太高怎么办", matterWith(true),
                AiMessage.from("经核实，违约金过高可以请求法院酌减。"),
                AiMessage.from("维持上述结论。"));
        assertEquals(2, modelRequests.size() - reqBefore, "法宝在没查却写经核实+法律结论必须触发补标");
        String posSaved = mockingDetails(messageService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class))
                .reduce((a, b) -> b).orElse("");
        assertTrue(posSaved.contains("未核实"), posSaved);

        for (String neg : List.of(
                "经核实合同第三条，付款期限为30日",
                "经核实，甲方名称前后一致",
                "已核对付款凭证",
                "已改好，并已核对全部12处",
                "经核实，双方约定由北京仲裁委员会仲裁",
                "经核实，判决书记载法院支持了违约金请求",
                "经核对营业执照，法定代表人姓名一致。",
                "已核对全部修订，争议解决条款仍写明适用中华人民共和国法律。",
                "经核实，注册地址与营业执照一致。")) {
            reqBefore = modelRequests.size();
            String negNote = lawTurn("offered-never-called-neg-" + neg.hashCode(), "帮我核对一下", matterWith(true), AiMessage.from(neg));
            assertEquals(1, modelRequests.size() - reqBefore, "复核反例不应触发补标：" + neg);
            assertEquals("", negNote, "复核反例不应出 amountNote：" + neg);
            String negSaved = mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .map(i -> i.getArgument(4, String.class))
                    .reduce((a, b) -> b).orElse("");
            assertFalse(negSaved.contains("未核实"), "复核反例不应附未核实：" + negSaved);
        }

        // 5. 正式复核小问题 4（桌面端，未登录时漏认说法）与必改 2（未登录时两句材料句仍不误标）
        when(tools.unusableToolNames()).thenReturn(com.checkba.service.ai.tools.LegalTools.pkulawToolNames());
        for (String claim : List.of(
                "我查证过了，违约金过高可以请求法院酌减。",
                "以上法律依据核对无误。",
                "According to PKULaw, excessive liquidated damages may be reduced.",
                "Excessive liquidated damages may be reduced by the court. Verified.")) {
            reqBefore = modelRequests.size();
            lawTurn("issue4-desktop-" + claim.hashCode(), "违约金能调低吗", matterWith(true),
                    AiMessage.from(claim), AiMessage.from("维持上述结论。"));
            assertEquals(2, modelRequests.size() - reqBefore, "未登录时应认出核实说法：" + claim);
        }
        for (String mat : List.of(
                "经核对营业执照，法定代表人姓名一致。",
                "已核对全部修订，争议解决条款仍写明适用中华人民共和国法律。")) {
            reqBefore = modelRequests.size();
            lawTurn("issue2-desktop-" + mat.hashCode(), "帮我核对", matterWith(true), AiMessage.from(mat));
            assertEquals(1, modelRequests.size() - reqBefore, "未登录时材料句不应误标：" + mat);
        }

        // 6. PR #2872 复核必改（桌面端）：含合同/协议/文件词但有法律结论必须标；三句反例保持不标；第585条句必须标
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        for (String mustFlag : List.of(
                "已查证，合同约定的违约金过高可以调低。",
                "经核实，合同约定的违约金过高，法院会酌减。",
                "经核实，该协议约定的竞业限制期限超过两年无效。",
                "经核实，本文件约定的标准明显偏高，法院一般会调低。")) {
            reqBefore = modelRequests.size();
            lawTurn("conclusion-over-contract-" + mustFlag.hashCode(), "违约金能调低吗", matterWith(true),
                    AiMessage.from(mustFlag), AiMessage.from("维持上述结论。"));
            assertEquals(2, modelRequests.size() - reqBefore, "桌面端法律结论不应被合同/文件词压过：" + mustFlag);
            String saved = mockingDetails(messageService).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                    .map(i -> i.getArgument(4, String.class))
                    .reduce((a, b) -> b).orElse("");
            assertTrue(saved.contains("未核实"), "桌面端兜底应标未核实：" + saved);
        }
        String art585ContractNote = lawTurn("art585-with-contract-desktop", "违约金过高怎么办", matterWith(true),
                AiMessage.from("本合同的违约金过高，对第585条的适用没有障碍。"));
        assertTrue(art585ContractNote.contains("未核实") && art585ContractNote.contains("第585条"), art585ContractNote);

        // 7. PR #2872 复核（绑定 f85ae9b31f，桌面端）：文书+法律结论与3句回归结论必标；纯转述合同/诉状不误标
        for (String mustFlag : List.of(
                "经核实，判决书认定的违约金过高，法院会酌减。",
                "经核实，判决书已过上诉期，可以申请强制执行。",
                "经核实，人民法院通常把违约金压到损失的百分之三十。",
                "经核实，竞业限制最长两年。",
                "I have verified that liquidated damages above 30% of the loss are excessive.")) {
            reqBefore = modelRequests.size();
            lawTurn("doc-report-flag-desktop-" + mustFlag.hashCode(), "请问如何处理", matterWith(true),
                    AiMessage.from(mustFlag), AiMessage.from("维持上述结论。"));
            assertEquals(2, modelRequests.size() - reqBefore, "桌面端应标出：" + mustFlag);
        }
        for (String reportOnly : List.of(
                "经核实，合同第八条约定，逾期付款的一方承担违约责任。",
                "经核实，原告在起诉状里请求法院解除合同。",
                "I have verified that the contract caps liability at $1 million.",
                "I have verified that the agreement says either party may terminate on 30 days notice.")) {
            reqBefore = modelRequests.size();
            String reportNote = lawTurn("doc-report-skip-desktop-" + reportOnly.hashCode(), "帮我核对", matterWith(true),
                    AiMessage.from(reportOnly));
            assertEquals(1, modelRequests.size() - reqBefore, "桌面端纯转述合同/诉状不应触发补标：" + reportOnly);
            assertEquals("", reportNote, "桌面端纯转述不应出 amountNote：" + reportOnly);
        }
    }

    /** dev-board#3072（桌面端，用录好的法宝回复实跑）：查到的条文和回答里的直接引用原话或期限/数字对不上时提示，正确节选与不同数字写法不误报。 */
    @Test
    void statuteContentMismatchIsNotedOnDesktopWithoutFalsePositives() throws Exception {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.unusableToolNames()).thenReturn(java.util.Set.of());
        String found1082 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        AiMessage call1082 = AiMessage.from(List.of(ToolExecutionRequest.builder().id("c1082").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}").build()));
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(found1082, null, true));

        // 1. 直接引用原话被改字 -> amountNote 提示并点名第1082条
        String quoteMismatch = lawTurn("cm-quote-bad", "民法典第1082条是什么", matterWith(true), call1082,
                AiMessage.from("《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方可以提出离婚。”"));
        assertTrue(quoteMismatch.contains("1082") && quoteMismatch.contains("原话"), quoteMismatch);
        assertFalse(quoteMismatch.contains("已核对") || quoteMismatch.contains("已核实"), quoteMismatch);

        // 2. 期限写错（一年写成两年）-> amountNote 提示并说清哪里不一样
        String durationMismatch = lawTurn("cm-dur-bad", "分娩后多久男方不能提离婚", matterWith(true), call1082,
                AiMessage.from("《民法典》第1082条规定，女方分娩后两年内男方不得提出离婚。"));
        assertTrue(durationMismatch.contains("1082") && durationMismatch.contains("两年") && durationMismatch.contains("一年"), durationMismatch);

        // 3. 对照：正确节选（省略号）与阿拉伯数字写法 -> 绝不误报
        assertEquals("", lawTurn("cm-quote-ok", "民法典第1082条是什么", matterWith(true), call1082,
                AiMessage.from("《民法典》第1082条规定：“女方在怀孕期间……男方不得提出离婚。”")));
        assertEquals("", lawTurn("cm-dur-ok", "分娩后多久男方不能提离婚", matterWith(true), call1082,
                AiMessage.from("《民法典》第1082条规定，女方分娩后1年内或终止妊娠后6个月内，男方不得提出离婚。")));
    }

    /** 重启后账本空了：历史里引着的法律数据库结果仍算出处；历史里别的工具读回来的、助理自己说过的不算。 */
    @Test
    void anArticleFoundInAnEarlierTurnHasASource() {
        AiMessage answer = AiMessage.from("按《民法典》第585条可以酌减。");
        String quoted = "查过了。\n\n[Earlier result of %s, as read then:]\n《民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。\n[End of earlier result]";
        // 历史里的 law_search 结果改成法宝检索真实回执的逐条记录形状：检索结果里的自由文本条文不算出处（#3050 第八轮 B2）
        // 第十轮起：语义检索引回时带当时的参数行（HistoryReplayShape），没有参数行的 law_search 引文不补记
        history("查过了。\n\n[Earlier result of law_search, as read then:]\n[Call arguments: {\"query\":\"违约金\"}]\n"
                + SEARCH_RECORD_585 + "\n[End of earlier result]");
        assertEquals("", lawTurn("law-earlier", "可以吗", matterWith(true), answer));
        int round = 0;
        for (String none : List.of(quoted.formatted("search_web"), quoted.formatted("extract_file_text"), "按《民法典》第五百八十五条可以。")) {
            history(none);
            assertTrue(lawTurn("law-earlier-none-" + round++, "可以吗", matterWith(true), answer).startsWith(LAW_ZH), none);
        }
    }

    /** 助理自己写进文件的字也核对，写过的文件回头再读不算出处；打开着的助理草稿不算。 */
    @Test
    void whatTheAssistantWroteIntoAFileIsCheckedAndIsNeverASource() {
        when(tools.isReadOnlyTool(any())).thenAnswer(inv -> !"write_docx".equals(inv.getArgument(0)));
        when(tools.execute(any(), any(), any())).thenAnswer(inv -> new ToolRegistry.ToolResult("write_docx".equals(inv.getArgument(0))
                ? "{\"status\":\"success\",\"db_id\":88}" : "依照《民法典》第五百八十五条", null, true));
        AiMessage write = AiMessage.from(List.of(ToolExecutionRequest.builder().id("w").name("write_docx")
                .arguments("{\"fileName\":\"函.docx\",\"markdownContent\":\"依照《民法典》第五百八十五条\"}").build()));
        AiMessage read = AiMessage.from(List.of(ToolExecutionRequest.builder().id("r").name("extract_file_text").arguments("{\"fileId\":88}").build()));
        assertEquals(LAW_ZH + "（《民法典》第五百八十五条（写入的文件里））", lawTurn("law-write", "写一封函", matterWith(true), write, AiMessage.from("已写好。")));
        assertEquals(LAW_ZH + "（《民法典》第585条）", lawTurn("law-reread", "写一封函", matterSaying(88L, "依照《民法典》第五百八十五条"), write, read,
                AiMessage.from("已写好，依据《民法典》第585条。")));
        var files = (ProjectFileService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "projectFileService");
        when(files.findFile(9L)).thenReturn(Optional.of(new com.checkba.model.entity.ProjectFile()));
        var matter = matterWith(true);
        when(matter.draft(any())).thenReturn(true);
        system("rules <active_document id=\"9\" name=\"草稿.docx\"><![CDATA[依照《民法典》第五百八十五条]]></active_document>");
        assertTrue(lawTurn("law-draft", "可以吗", matter, AiMessage.from("按《民法典》第585条可以。")).startsWith(LAW_ZH));
    }

    /** 按路径读：读的是助理自己写的那份，不算出处；读的是别的文件，同一条法条照样有出处。 */
    @Test
    void readingByPathKnowsWhichFileItIs() {
        var files = (ProjectFileService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "projectFileService");
        var own = new com.checkba.model.entity.ProjectFile();
        own.setId(88L);
        own.setProjectId(3L);
        own.setFilePath("projects/3/函.docx");
        when(files.findFile(88L)).thenReturn(Optional.of(own));
        var root = java.nio.file.Path.of("/awd-none/projects/3");
        orchestrator.storagePaths = mock(com.checkba.storage.ProjectStorageResolver.class);
        when(orchestrator.storagePaths.projectRoot(3L)).thenReturn(root);
        when(orchestrator.storagePaths.resolve("projects/3/函.docx")).thenReturn(root.resolve("函.docx"));
        when(tools.isReadOnlyTool(any())).thenAnswer(i -> !"write_docx".equals(i.getArgument(0)));
        when(tools.execute(any(), any(), any())).thenAnswer(i -> new ToolRegistry.ToolResult("write_docx".equals(i.getArgument(0))
                ? "{\"status\":\"success\",\"db_id\":88}" : "依照《民法典》第五百八十五条", null, true));
        AiMessage write = AiMessage.from(List.of(ToolExecutionRequest.builder().id("w").name("write_docx")
                .arguments("{\"fileName\":\"函.docx\",\"markdownContent\":\"依照《民法典》第五百八十五条\"}").build()));
        AiMessage done = AiMessage.from("已写好，依据《民法典》第585条。");
        int round = 0;
        for (String path : List.of("函.docx", "./函.docx", "来往/../函.docx", root + "/函.docx"))
            assertEquals(LAW_ZH + "（《民法典》第585条）", lawTurn("law-own-by-path-" + round++, "写一封函", matterSaying(88L, "依照《民法典》第五百八十五条"), write,
                    readByPath(path), done), path);
        for (String path : List.of("原始资料.txt", "来往/函.docx", root + "/来往/函.docx"))
            assertEquals("", lawTurn("law-other-by-path-" + round++, "写一封函", matterWith(true), write, readByPath(path), done), path);
    }

    private static AiMessage readByPath(String path) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("r").name("read_file").arguments("{\"filePath\":\"" + path + "\"}").build()));
    }

    /** 改过一份参考文档，不影响另一份参考文档里本来就有的引用。 */
    @Test
    void writingInOneReferenceDocumentLeavesTheOtherAsASource() {
        when(tools.isReadOnlyTool(any())).thenAnswer(i -> !"ref_edit".equals(i.getArgument(0)));
        when(tools.execute(any(), any(), any())).thenAnswer(i -> new ToolRegistry.ToolResult("依照《民法典》第五百八十五条", null, true));
        AiMessage edit = AiMessage.from(List.of(ToolExecutionRequest.builder().id("e").name("ref_edit")
                .arguments("{\"ref\":\"open:a\",\"command\":\"replace_text\",\"argsJson\":\"{\\\"findText\\\":\\\"甲\\\",\\\"replaceText\\\":\\\"《民法典》第585条\\\"}\"}").build()));
        AiMessage done = AiMessage.from("已改好，依据《民法典》第585条。");
        assertEquals("", lawTurn("law-ref-other", "改一下", matterWith(true), edit, readRef("open:b"), done));
        assertTrue(lawTurn("law-ref-same", "改一下", matterWith(true), edit, readRef("open:a"), done).startsWith(LAW_ZH));
    }

    private static AiMessage readRef(String ref) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("r").name("ref_read").arguments("{\"ref\":\"" + ref + "\"}").build()));
    }

    /** 金额与法条各查各的：一样没查完，另一样照说，法条没查完的说没核对完；只查还没有出处的那一样。 */
    @Test
    void oneUnfinishedCheckDoesNotSilenceTheOther() {
        String said = "违约金会不会被调低";
        AiMessage both = AiMessage.from("违约金合计2,265元。《民法典》第585条允许酌减。");
        var noLaws = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(noLaws.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new com.checkba.service.assignment.MatterAmounts.Found(new java.util.TreeSet<>(), true, Map.of(), false));
        assertEquals(LATE_ZH + "（指：2,265元）\n" + LAW_UNFINISHED_ZH, lawTurn("law-half-a", said, noLaws, both));
        var noAmounts = mock(com.checkba.service.assignment.MatterAmounts.class);
        when(noAmounts.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new com.checkba.service.assignment.MatterAmounts.Found(new java.util.TreeSet<>(), false, Map.of(), true));
        assertEquals(UNFINISHED_ZH + "（指：2,265元）\n" + LAW_ZH + "（《民法典》第585条）", lawTurn("law-half-b", said, noAmounts, both), "amounts first, then statutes, each once");
        verify(noAmounts).of(any(), any(), eq(true), eq(true));
        var matter = matterWith(true);
        lawTurn("law-only", said, matter, AiMessage.from("《民法典》第585条允许酌减。"));
        verify(matter).of(any(), any(), eq(false), eq(true));
        var money = matterWith(true);
        lawTurn("law-money", said, money, AiMessage.from("违约金合计2,265元。"));
        verify(money).of(any(), any(), eq(true), eq(false));
    }

    /** 以前存下的记忆不算出处，不管由哪个工具读回来；同一个工具读回来的知识库笔记、别的证据仍算。 */
    @Test
    void anAmountFoundOnlyInStoredMemoryGetsTheNotice() {
        AiMessage answer = AiMessage.from("违约金合计2,265元。");
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        String other = "- 范本/催告函.md | 引用写法 [[催告函]]\n  先发函\n", saved = "- AI Memory/租金.md | 引用写法 [[租金]]\n  违约金 2,265 元\n";
        String[][] memory = {{"memory_read", "违约金 2,265 元"}, {"memory_search", "违约金 2,265 元"}, {"memory_list", "违约金 2,265 元"}, {"query_memory", "违约金 2,265 元"},
                {"vault_read", "path=AI Memory/租金.md 引用写法 [[租金]]\n\n# 租金\n违约金 2,265 元"}, {"vault_search", "找到 2 篇相关笔记：\n" + saved + other},
                {"retrieve_evidence", "1. [ext:1] 无关\n   来源: a\n2. [memory:7] 违约金 2,265 元\n   来源: checkba://memory/7\n"}};
        String[][] material = {{"vault_read", "path=案件/租金.md 引用写法 [[租金]]\n\n违约金 2,265 元"}, {"vault_search", "找到 2 篇相关笔记：\n" + saved.replace("2,265", "1") + "- 案件/租金.md | 引用写法 [[租金]]\n  违约金 2,265 元\n"},
                {"retrieve_evidence", "1. [memory:7] 无关\n   来源: a\n2. [ext:1] 违约金 2,265 元\n   来源: b\n"}};
        for (String[] t : memory) assertTrue(afterReading("mem", t, answer).contains(LATE_ZH), t[0]);
        for (String[] t : material) assertEquals("", afterReading("mat", t, answer), t[0]);
    }

    private String afterReading(String key, String[] tool, AiMessage answer) {
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(tool[1], null, true));
        return lateChargeTurn(key + tool[0], "欠租情况怎么样", matterWith(true), AiMessage.from(List.of(tool(tool[0], "m"))), answer);
    }

    /** 「帮我记一下」先被问了是哪个案件：答完卡的那一轮是另一条回答，开头照样有这一句。上一条已经用「记住：」存过的，不补。 */
    @Test
    void aRequestThatLedToAQuestionCardIsStillAnswered() {
        var policy = assistantWorkspace(new ClientCapabilityService());
        when(policy.remember(any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        when(tools.execute(eq("ask_user"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        AiMessage card = AiMessage.from(List.of(ToolExecutionRequest.builder().id("q").name("ask_user")
                .arguments("{\"question\":\"哪个案件？\",\"options\":[\"甲\",\"乙\"]}").build()));
        for (String said : List.of("帮我记一下，客户只接受邮件", "记住：客户只接受邮件")) {
            sseEvents.clear();
            when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(card, AiMessage.from("明白，我记下：客户只接受邮件。")));
            String id = inbox.submit(request(said, "lead-" + said.length(), "steer"), 7L).getId();
            orchestrator.acceptInboxSubmission(id);
            assertEquals(said.startsWith("帮我"), sseEvents.toString().contains("没有存进记忆"), "said before the model asks anything: " + said);
            sseEvents.clear();
            String question = cn.hutool.json.JSONUtil.parseObj(rows.get(id).getRequestJson()).getStr("_clarificationQuestionId");
            orchestrator.acceptInboxSubmission(inbox.submit(request("<ask_user_answer id=\"" + question
                    + "\">\nQuestion: 哪个案件？\nSelected:\n- 甲\n</ask_user_answer>", "pick-" + said.length(), "steer"), 7L).getId());
            assertEquals(said.startsWith("帮我") ? 2 : 1, sseEvents.toString().split("没有存进记忆", -1).length, said);
        }
    }

    /** 律师确认了交办卡，这一轮真设成了：不能告诉律师没存；没设成就照说。 */
    @Test
    void anAssignmentSetInTheTurnIsNotCalledUnsaved() {
        assistantWorkspace(new ClientCapabilityService());
        when(tools.execute(eq("ask_user"), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        when(tools.execute(eq("create_assignment"), any(), any())).thenReturn(new ToolRegistry.ToolResult("已创建", null, true),
                new ToolRegistry.ToolResult("Error: not created", null, false));
        for (String key : List.of("set", "failed")) {
            when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(ToolExecutionRequest.builder().id("q").name("ask_user")
                    .arguments("{\"question\":\"执行？\",\"options\":[\"执行\",\"取消\"]}").build())), AiMessage.from("好的")));
            String id = inbox.submit(request("帮我记一下，每周一给我一份摘要", key, "steer"), 7L).getId();
            orchestrator.acceptInboxSubmission(id);
            String question = cn.hutool.json.JSONUtil.parseObj(rows.get(id).getRequestJson()).getStr("_clarificationQuestionId");
            inbox.rememberPendingCall(rows.get(id).getRunId(), question, new AgentInboxService.PendingCall("create_assignment", "{}"));
            sseEvents.clear();
            orchestrator.acceptInboxSubmission(inbox.submit(request("<ask_user_answer id=\"" + question
                    + "\">\nQuestion: 执行？\nSelected:\n- 执行\n</ask_user_answer>", key + "-ok", "steer"), 7L).getId());
            assertEquals(key.equals("failed"), sseEvents.toString().contains("没有存进记忆"), key + sseEvents);
        }
    }

    /** 中途插的一句要记：插话之后的那条回答开头有这一句，前一条没有；重启续跑后仍补在落库正文前，不重复。 */
    @Test
    void aSteeredRequestLeadsTheAnswerAfterIt() throws Exception {
        assistantWorkspace(new ClientCapabilityService());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("list_matters"), any(), any())).thenAnswer(inv -> {
            if (entered.getCount() > 0) { entered.countDown(); await(release); }
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("list_matters", "a"))),
                AiMessage.from("好的，已记下。")));
        var first = inbox.submit(request("起草一封催告函", "ld-1", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        inbox.submit(request("帮我记一下，客户只接受邮件", "ld-2", "steer"), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        var saved = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(messageService, atLeast(2)).upsertAssistantMessage(any(), any(), any(), any(), saved.capture());
        assertFalse(saved.getAllValues().get(0).contains("没有存进记忆"), saved.getAllValues().get(0));
        String last = saved.getValue();
        assertTrue(last.startsWith("这条没有存进记忆") && last.endsWith("好的，已记下。") && last.split("没有存进记忆", -1).length == 2, last);
        assertEquals(2, sseEvents.toString().split("没有存进记忆", -1).length);
    }

    /** 同一轮只说一次：开头说过，插话之后的新气泡不再说。先「记住：A」存了、再插话要记 B，B 没存，照说。 */
    @Test
    void theSentenceIsSaidOncePerTurn() throws Exception {
        var policy = assistantWorkspace(new ClientCapabilityService());
        when(policy.remember(any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        String[][] turns = {{"帮我记一下，客户只接受邮件", "日期改成周五"}, {"帮我记一下，客户只接受邮件", "再记一下，对方财务姓周"}, {"记住：客户只接受邮件", "帮我记一下，对方财务姓周"}};
        for (int i = 0; i < turns.length; i++) {
            sseEvents.clear();
            clearInvocations(messageService);
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            when(tools.execute(eq("list_matters"), any(), any())).thenAnswer(inv -> {
                if (entered.getCount() > 0) { entered.countDown(); await(release); }
                return new ToolRegistry.ToolResult("ok", null, true);
            });
            when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("list_matters", "once-" + i))),
                    AiMessage.from("好的，已记下。")));
            var first = inbox.submit(request(turns[i][0], "once-a" + i, "steer"), 7L);
            Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
            run.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            inbox.submit(request(turns[i][1], "once-b" + i, "steer"), 7L);
            release.countDown();
            run.join(5000);
            assertFalse(run.isAlive());
            assertEquals(2, sseEvents.toString().split("没有存进记忆", -1).length, String.join(" / ", turns[i]) + sseEvents);
            var saved = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(messageService, atLeast(2)).upsertAssistantMessage(any(), any(), any(), any(), saved.capture());
            assertEquals(i == 2, saved.getValue().startsWith("这条没有存进记忆"), saved.getValue());
        }
    }

    @Test
    void theLeadSurvivesARestart() {
        durableRunStates();
        var policy = assistantWorkspace(new ClientCapabilityService());
        var item = inbox.submit(request("帮我记一下，客户只接受邮件", "ld-restart", "steer"), 7L);
        when(tools.execute(eq("list_matters"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("two matters", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("list_matters", "t1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        wire(policy, new ClientCapabilityService());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("好的")));
        assertTrue(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));
        var saved = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(messageService, atLeastOnce()).upsertAssistantMessage(any(), any(), any(), any(), saved.capture());
        assertTrue(saved.getValue().startsWith("这条没有存进记忆") && saved.getValue().endsWith("好的"), saved.getValue());
        assertEquals(2, saved.getValue().split("没有存进记忆", -1).length, saved.getValue());
    }

    /** Office/WPS panes rebuild a reconnected answer from state_recovery.content alone: after a restart it still holds what was shown before the tool call. */
    @Test
    void recoveryContentAfterARestartKeepsTextShownBeforeTheToolCall() {
        durableRunStates();
        String lead = "我先修改第二条的表述：";
        var item = inbox.submit(request("只改第二条", "restart-lead", "steer"), 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("clause 2 written", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(lead, List.of(tool("write_clause", "tool-1")))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertNotNull(inbox.restartCheckpoint(item));

        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        sseEvents.clear();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("<final>第二条已改好。</final>")));
        assertTrue(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        String recovery = sseEvents.stream().filter(e -> e.startsWith("state_recovery:")).findFirst()
                .map(e -> e.substring("state_recovery:".length())).orElseThrow();
        String content = cn.hutool.json.JSONUtil.parseObj(recovery).getStr("content", "");
        assertTrue(content.contains(lead), "state_recovery.content must keep the text shown before the tool call: " + recovery);
    }

    /** 走查：助理写的文件开在前面，案件对话答「当前没有打开的文档」。开跑与插话两处都要说实情，助理对话与有当前文档时不说。 */
    @Test
    void aMatterChatIsToldThatTheOpenFileIsAnAssistants() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("list_matters"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("list_matters", "a"))),
                AiMessage.from("done"), AiMessage.from("done")));
        var opening = request("first", "af-1", "steer");
        opening.setAssistantFileOpen(true);
        var first = inbox.submit(opening, 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var steer = request("second", "af-2", "steer");
        steer.setAssistantFileOpen(true);
        inbox.submit(steer, 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        List<String> said = modelRequests.get(modelRequests.size() - 1).stream().filter(UserMessage.class::isInstance)
                .map(m -> ((UserMessage) m).singleText()).toList();
        for (String text : List.of("first", "second")) {
            assertTrue(said.stream().anyMatch(s -> s.startsWith(text + "\n\n") && s.contains("这份文件是助理写的，不属于当前案件。先点“存到案件…”把它存进案件再让我改，或者直接让那位助理改。")), said.toString());
        }

        modelRequests.clear();
        var withDocument = withOpenDocument(request("third", "af-3", "steer"));
        withDocument.setAssistantFileOpen(true);
        orchestrator.acceptInboxSubmission(inbox.submit(withDocument, 7L).getId());
        orchestrator.acceptInboxSubmission(inbox.submit(request("fourth", "af-4", "steer"), 7L).getId());
        assertTrue(modelRequests.stream().flatMap(List::stream).noneMatch(m -> m instanceof UserMessage u && u.singleText().contains("助理写的")));
    }

    @Test
    void aRestartedAssistantChatIsStillAnAssistantChat() {
        durableRunStates();
        var caps = new ClientCapabilityService();
        var policy = assistantWorkspace(caps);
        var item = inbox.submit(withOpenDocument(request("look at my matters", "as-restart", "steer")), 7L);
        when(tools.execute(eq("list_matters"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("two matters", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("list_matters", "t1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, orchestrator.pendingRestarts(7L).size());

        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        caps = new ClientCapabilityService();
        wire(policy, caps);
        var evolution = mock(com.checkba.service.ai.harness.HarnessEvolutionService.class);
        orchestrator.setHarnessEvolutionService(evolution);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        // 桌面上此刻开着 99 号文档：不是这段对话的当前文档，不拿它核对，也不带进去
        assertTrue(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));
        assertEquals(2, modelRequests.size());
        assertEquals(ClientCapabilityService.Capability.NONE, caps.capabilityOf(CONV));
        verify(tools, times(2)).assistantChatSpecifications(CONV);
        verify(tools, never()).getAllSpecifications(any(), any());
        var pipeline = (MemoryPipelineService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "memoryPipelineService");
        verifyNoInteractions(pipeline, evolution);
    }

    @Test
    void anAssistantDeletedMeanwhileEndsItsChatInPlainWords() throws Exception {
        String gone = "这个助理已经不在了，不能再继续这段对话。";
        var caps = new ClientCapabilityService();
        var policy = assistantWorkspace(caps);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("must not run")));
        // 已受理、还没起跑时删掉
        var tasks = new ArrayList<Runnable>();
        orchestrator.setTurnExecutor(tasks::add);
        orchestrator.acceptInboxSubmission(inbox.submit(request("hello", "gone-1", "steer"), 7L).getId());
        when(policy.closedReason(42L, 7L)).thenReturn(gone);
        tasks.get(0).run();
        assertTrue(sseEvents.stream().anyMatch(e -> e.startsWith("error:") && e.contains(gone)), sseEvents.toString());
        // 删掉之后再发，以及不经收件箱的入口
        var later = inbox.submit(request("still there?", "gone-2", "steer"), 7L);
        assertEquals(gone, assertThrows(SecurityException.class, () -> orchestrator.acceptInboxSubmission(later.getId())).getMessage());
        orchestrator.handleUserMessage(request("direct", "gone-3", "steer"), 7L);
        if (tasks.size() > 1) tasks.get(1).run();
        assertTrue(modelRequests.isEmpty());
        verifyNoInteractions(assembler);
        verify(messageService, never()).saveMessage(any(), any(), any(), eq("USER"), any(), any(), any());
        assertNull(orchestrator.activeRunId(CONV));
    }

    private void revokeExecution(String change) {
        if ("client".equals(change)) when(members.isClient(42L, 7L)).thenReturn(true);
        else when(members.hasReadPermission(42L, 7L)).thenReturn(false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"other-user", "other-project"})
    void permissionMixedSteeringBatchIsInterruptedBeforeItsTextIsApplied(String kind) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("done", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "mixed-read"))), AiMessage.from("must not run")));
        var first = inbox.submit(request("initial authorized turn", "mixed-first", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var next = request("mismatched durable instruction", "mixed-pending", "steer");
        if ("other-project".equals(kind)) next.setProjectId(99L);
        // Both identities/projects are individually staff-authorized: they still cannot be
        // silently executed in the original run's project/user scope.
        when(members.hasReadPermission(99L, 7L)).thenReturn(true);
        when(members.hasReadPermission(42L, 8L)).thenReturn(true);
        var mixed = inbox.submit(next, "other-user".equals(kind) ? 8L : 7L);
        release.countDown(); run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(1, modelRequests.size());
        assertEquals(AgentInboxService.INTERRUPTED, mixed.getState());
        assertEquals(AgentInboxService.INTERRUPTED, first.getState());
        verify(messageService, never()).saveMessage(any(), any(), eq(CONV), eq("USER"), eq(next.getMessage()), any(), any());
        assertNull(orchestrator.activeRunId(CONV));
    }

    @Test
    void steerDuringFirstToolIsAppliedOnceAndSkipsPendingWriteWithNativePairing() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            toolEntered.countDown();
            assertTrue(releaseTool.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("read-result", null, true);
        });
        when(tools.execute(eq("write"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("written", null, true));

        StreamingChatLanguageModel model = scripted(
                AiMessage.from(List.of(tool("read", "r1"), tool("write", "w1"))),
                AiMessage.from("done after steer"));
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        AgentInboxItem initial = inbox.submit(request("original", "initial", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(initial.getId(), false));
        run.start();
        assertTrue(toolEntered.await(5, TimeUnit.SECONDS));

        AgentInboxItem steer = inbox.submit(request("change direction", "steer-key", "steer"), 7L);
        AgentInboxItem duplicate = inbox.submit(request("duplicate text", "steer-key", "steer"), 7L);
        assertEquals(steer.getId(), duplicate.getId());
        assertEquals(orchestrator.activeRunId(CONV), orchestrator.acceptInboxSubmission(duplicate.getId()));

        releaseTool.countDown();
        run.join(5000);
        assertFalse(run.isAlive());

        verify(tools, never()).execute(eq("write"), any(), any());
        assertEquals(2, rows.size());
        assertEquals(AgentInboxService.APPLIED, rows.get(steer.getId()).getState());
        assertEquals(rows.get(initial.getId()).getRunId(), rows.get(steer.getId()).getRunId());
        assertEquals(2, modelRequests.size());
        List<ChatMessage> next = modelRequests.get(1);
        assertEquals(1, next.stream().filter(m -> text(m).contains("change direction")).count());
        assertTrue(next.stream().filter(m -> m instanceof ToolExecutionResultMessage)
                .anyMatch(m -> text(m).contains("superseded")), "skipped native write must have a paired result");
        // 两条 USER 行都要带着 clientRequestId 落库：它是「回退到这条消息」唯一在
        // 消息落库前就存在的定位键（dev-board#779 K1）。插话进来的那条同样要有——
        // 运行中发出的消息最可能被用户回过头来改。
        verify(messageService).saveMessage(any(), any(), eq(CONV), eq("USER"), eq("original"), any(), eq("initial"));
        verify(messageService).saveMessage(any(), any(), eq(CONV), eq("USER"), eq("change direction"), any(), eq("steer-key"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void legalSourceSteeringDropsOldRequestGateButKeepsVendorFailureBudget(boolean sourceDown) {
        when(tools.getAllSpecifications(any(), any())).thenReturn(
                List.of("get_law_article", "search_web", "browse_url", "memory_list").stream()
                        .map(name -> ToolSpecification.builder().name(name).description(name).build()).toList());
        doAnswer(inv -> {
            String prompt = inv.getArgument(2);
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"),
                    UserMessage.from("民法典第1082条是什么"), UserMessage.from(prompt), UserMessage.from(prompt)));
        }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(tools.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "Error: " + com.checkba.service.ai.tools.LegalTools.VENDOR_UNAVAILABLE_MARKER, null, true));
        when(tools.execute(eq("memory_list"), any(), any())).thenAnswer(inv -> {
            inbox.submit(request("改为只查官网，不用法宝", "legal-source-steer", "steer"), 7L);
            return new ToolRegistry.ToolResult("no saved notes", null, true);
        });
        when(tools.execute(eq("search_web"), any(), any())).thenReturn(new ToolRegistry.ToolResult("web result", null, true));
        when(tools.execute(eq("browse_url"), any(), any())).thenReturn(new ToolRegistry.ToolResult("page text", null, true));
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(tool(sourceDown ? "get_law_article" : "search_web", "first")),
                AiMessage.from(tool("memory_list", "steering-boundary")),
                AiMessage.from(tool("search_web", "web-1")),
                AiMessage.from(tool("browse_url", "web-2")),
                AiMessage.from(tool("search_web", "web-3")),
                AiMessage.from("资料待核对。")));

        AgentInboxItem first = inbox.submit(request("民法典第938条是什么", "legal-source-first", "steer"), 7L);
        orchestrator.acceptInboxSubmission(first.getId(), false);

        assertTrue(modelToolNames.get(0).contains("get_law_article"), "法条工具必须确实下发");
        assertTrue(rows.values().stream().anyMatch(r -> "legal-source-steer".equals(r.getClientRequestId())
                && AgentInboxService.APPLIED.equals(r.getState())));
        assertTrue(modelRequests.stream().anyMatch(ms -> ms.stream().anyMatch(m -> m instanceof UserMessage
                && text(m).contains("改为只查官网，不用法宝"))));
        if (!sourceDown) assertTrue(modelRequests.stream().anyMatch(ms -> ms.stream().anyMatch(m ->
                m instanceof ToolExecutionResultMessage && text(m).contains("未执行"))), "插话前确实先拦网页");
        verify(tools, times(sourceDown ? 1 : 2)).execute(eq("search_web"), any(), any());
        verify(tools, times(1)).execute(eq("browse_url"), any(), any());
    }

    /** 运行中插进来的消息：附件正文不进消息栈（只有用户那句话进），模型得自己去读，所以点名「没打开」（dev-board#2588）。 */
    @Test
    void aFileAttachedMidRunIsNotCountedAsRead() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        org.mockito.Mockito.doReturn(1L).when(messageService).countByConversationId(any());   // 对话的第一句
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        doAnswer(inv -> {
            if ("这周有哪些日期？".equals(inv.getArgument(2, String.class))) {
                inv.getArgument(11, ContextTurnSink.class).attachment("5550", "传票.docx", "docx", "file", false);
            }
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("q")));
        }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("done")));
        AgentInboxItem first = inbox.submit(request("original", "mid-1", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AiAgentController.AgentChatRequest steer = request("这周有哪些日期？", "mid-2", "steer");
        AiAgentController.ContextItem file = new AiAgentController.ContextItem();
        file.setId("5550");
        file.setName("传票.docx");
        steer.setContextItems(List.of(file));
        inbox.submit(steer, 7L);
        release.countDown();
        run.join(5000);
        assertTrue(modelRequests.get(1).stream().anyMatch(m -> text(m).contains("〈传票.docx〉：没打开")), modelRequests.get(1).toString());
    }

    @Test
    void steeringAttachmentIsAugmentedIntoTheNextModelRequest() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            toolEntered.countDown();
            releaseTool.await(5, TimeUnit.SECONDS);
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        doAnswer(inv -> {
                    List<?> contexts = inv.getArgument(3);
                    String text = contexts != null && !contexts.isEmpty()
                            ? "AUGMENTED_ATTACHMENT:88" : inv.getArgument(2, String.class);
                    return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"),
                            UserMessage.from(text == null ? "original" : text)));
                }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("done")));

        AgentInboxItem first = inbox.submit(request("original", "i", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(toolEntered.await(5, TimeUnit.SECONDS));
        AiAgentController.AgentChatRequest steerRequest = request("use attached contract", "attachment", "steer");
        AiAgentController.ContextItem context = new AiAgentController.ContextItem();
        context.setId("88");
        context.setName("contract.docx");
        steerRequest.setContextItems(List.of(context));
        inbox.submit(steerRequest, 7L);
        releaseTool.countDown();
        run.join(5000);

        assertTrue(modelRequests.get(1).stream().anyMatch(m -> text(m).contains("AUGMENTED_ATTACHMENT:88")));
    }

    @Test
    void steerBetweenXmlToolsCancelsTheRemainingCallAndPreservesFeedback() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            toolEntered.countDown();
            assertTrue(releaseTool.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("read-result", null, true);
        });
        when(tools.execute(eq("write"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("written", null, true));
        when(xml.containsToolCall(anyString()))
                .thenAnswer(inv -> inv.getArgument(0, String.class).contains("<tool_code>"));
        when(xml.extractProcessName(anyString())).thenReturn(Optional.empty());
        when(xml.parse(anyString())).thenReturn(List.of(
                new XmlToolCallParser.ParsedCall("read", "{}", "read()"),
                new XmlToolCallParser.ParsedCall("write", "{}", "write()")));
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from("<tool_code>read()</tool_code><tool_code>write()</tool_code>"),
                AiMessage.from("done after XML steer")));

        AgentInboxItem first = inbox.submit(request("original", "xml-first", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(toolEntered.await(5, TimeUnit.SECONDS));
        AgentInboxItem steer = inbox.submit(request("change XML direction", "xml-steer", "steer"), 7L);
        releaseTool.countDown();
        run.join(5000);

        assertFalse(run.isAlive());
        verify(tools, never()).execute(eq("write"), any(), any());
        assertEquals(AgentInboxService.APPLIED, rows.get(steer.getId()).getState());
        List<ChatMessage> next = modelRequests.get(1);
        assertTrue(next.stream().anyMatch(m -> text(m).contains("change XML direction")));
        assertTrue(next.stream().anyMatch(m -> text(m).contains("Status: CANCELLED")),
                "skipped XML tool must leave cancellation feedback in the model stack");
    }

    @Test
    void queuedInputRacingWithFinalizationStartsExactlyOnce() throws Exception {
        CountDownLatch finalReady = new CountDownLatch(1);
        CountDownLatch releaseFinal = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                complete(messages, handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                complete(messages, handler);
            }
            private void complete(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                modelRequests.add(new ArrayList<>(messages));
                if (calls.incrementAndGet() == 1) {
                    finalReady.countDown();
                    await(releaseFinal);
                    handler.onNext("first done");
                    handler.onComplete(Response.from(AiMessage.from("first done")));
                } else {
                    handler.onNext("queued done");
                    handler.onComplete(Response.from(AiMessage.from("queued done")));
                }
            }
        };
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        AgentInboxItem first = inbox.submit(request("first", "first", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(finalReady.await(5, TimeUnit.SECONDS));
        AgentInboxItem queued = inbox.submit(request("follow-up", "q", "queue"), 7L);
        assertEquals(AgentInboxService.PENDING, rows.get(queued.getId()).getState());
        releaseFinal.countDown();
        run.join(5000);

        assertEquals(2, calls.get());
        assertEquals(AgentInboxService.APPLIED, rows.get(queued.getId()).getState());
        assertNotEquals(rows.get(first.getId()).getRunId(), rows.get(queued.getId()).getRunId());
        assertEquals(1, modelRequests.stream()
                .filter(stack -> stack.stream().anyMatch(m -> text(m).contains("follow-up"))).count());
        assertNull(orchestrator.activeRunId(CONV));
        assertTrue(sseEvents.stream().noneMatch(e -> e.startsWith("input_applied:") && e.contains(first.getId())),
                "originating POST must not emit input_applied");
        int snapshotIndex = indexOfEvent("inbox_updated", rows.get(queued.getId()).getRunId());
        int appliedIndex = indexOfEvent("input_applied", queued.getId());
        assertTrue(snapshotIndex >= 0 && appliedIndex > snapshotIndex,
                "new-run snapshot must precede applied event: " + sseEvents);
    }

    /**
     * v0.38.3 走查 D3：一轮正常结束、队列里还有待处理条目时，收尾曾经先关流再接续下一条——
     * 接续那一轮的 inbox_updated / input_applied / 正文全部发进一个已经没有 emitter 的会话，
     * 前端既没有新气泡也没有停止键，已执行的条目一直挂在「待处理」里。
     * 还有下一条要跑时不许关流；关流只发生在队列真正跑空之后。
     */
    @Test
    void finishingWithQueuedFollowUpKeepsTheStreamOpenForTheContinuedRun() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                complete(handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                complete(handler);
            }
            private void complete(StreamingResponseHandler<AiMessage> handler) {
                if (calls.incrementAndGet() == 1) {
                    firstReady.countDown();
                    await(releaseFirst);
                }
                handler.onNext("done " + calls.get());
                handler.onComplete(Response.from(AiMessage.from("done " + calls.get())));
            }
        };
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        AgentInboxItem first = inbox.submit(request("first", "keep-open-first", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));
        AgentInboxItem queued = inbox.submit(request("follow-up", "keep-open-queued", "queue"), 7L);
        releaseFirst.countDown();
        run.join(5000);

        assertEquals(2, calls.get());
        int appliedIndex = indexOfEvent("input_applied", queued.getId());
        int firstClose = -1;
        for (int i = 0; i < sseEvents.size(); i++) {
            if (sseEvents.get(i).startsWith("close:")) { firstClose = i; break; }
        }
        assertTrue(appliedIndex >= 0, "queued run must emit input_applied: " + sseEvents);
        assertTrue(firstClose > appliedIndex,
                "stream was closed before the continued run started emitting: " + sseEvents);
        assertEquals(1, sseEvents.stream().filter(e -> e.startsWith("close:")).count(),
                "the stream closes once, after the queue drains: " + sseEvents);
    }

    @Test
    void cancellationPausesQueuedFollowUpInsteadOfAutoDrainingIt() throws Exception {
        CountDownLatch toolEntered = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            toolEntered.countDown();
            assertTrue(releaseTool.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("read-result", null, true);
        });
        AtomicInteger calls = new AtomicInteger();
        StreamingChatLanguageModel delegate = scripted(
                AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("should not be reached"));
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                calls.incrementAndGet();
                delegate.generate(messages, handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                calls.incrementAndGet();
                delegate.generate(messages, specifications, handler);
            }
        };
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);

        AgentInboxItem first = inbox.submit(request("first", "cancel-first", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId(), false));
        run.start();
        assertTrue(toolEntered.await(5, TimeUnit.SECONDS));
        AgentInboxItem queued = inbox.submit(request("later", "cancel-queued", "queue"), 7L);
        orchestrator.setCancelled(CONV);
        releaseTool.countDown();
        run.join(5000);

        assertFalse(run.isAlive());
        assertEquals(1, calls.get());
        assertEquals(AgentInboxService.PENDING, rows.get(queued.getId()).getState());
        assertNull(orchestrator.activeRunId(CONV));

        String cancelledRunId = rows.get(first.getId()).getRunId();
        inbox.edit(CONV, queued.getId(), null, AgentInboxService.STEER, null, queued.getRevision());
        orchestrator.acceptInboxSubmission(queued.getId());
        assertEquals(2, calls.get());
        assertEquals(AgentInboxService.APPLIED, rows.get(queued.getId()).getState());
        assertNotEquals(cancelledRunId, rows.get(queued.getId()).getRunId());
        assertNull(orchestrator.activeRunId(CONV));
    }

    private ToolDecisionPolicy installDecision() {
        var policy = mock(ToolDecisionPolicy.class);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "toolDecisionPolicy", policy);
        orchestrator.setToolDisclosurePolicy(new ToolDisclosurePolicy(false));
        when(modelFactory.resolveTarget(any(), eq(false))).thenReturn(new ChatModelFactory.ResolvedTarget(
                com.checkba.config.AiModelProperties.Provider.OPENROUTER, MODEL));
        var specs = List.of("extract_file_text", "read_file", "doc_set_font", "doc_accept_revision", "memory_list", "memory_read")
                .stream().map(n -> ToolSpecification.builder().name(n).description(n).build()).toList();
        when(tools.getAllSpecifications(any(), any())).thenReturn(specs);
        var catalog = ToolSpecification.builder().name("list_tools").description("catalog").build();
        when(tools.resolve(eq("list_tools"), eq(CONV))).thenReturn(Optional.of(
                new ToolRegistry.RegisteredTool(null, null, catalog, null, false)));
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        return policy;
    }

    @Test void decisionOffAndAskKeepOriginalPathWithoutCalls() {
        var decision = installDecision();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        orchestrator.handleUserMessage(request("off", "off", "steer"), 7L);
        var ask = request("ask", "ask", "steer");
        ask.setDecisionAssistEnabled(true);
        ask.setMode("ASK");
        orchestrator.handleUserMessage(ask, 7L);
        verifyNoInteractions(decision);
        assertTrue(modelToolNames.get(0).contains("doc_set_font"));
        assertFalse(modelToolNames.get(0).contains("list_tools"));
    }

    @Test void decisionFallbackKeepsAllToolsAndDoesNotRetryNextRound() {
        var decision = installDecision();
        when(decision.select(any(), any(), any())).thenReturn(Optional.empty());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("extract_file_text", "read"))), AiMessage.from("done")));
        var request = request("synthetic original input", "fallback", "steer");
        request.setDecisionAssistEnabled(true);
        orchestrator.handleUserMessage(request, 7L);
        assertEquals(2, modelToolNames.size());
        assertEquals(modelToolNames.get(0), modelToolNames.get(1));
        assertTrue(modelToolNames.get(0).contains("doc_set_font"));
        verify(decision, times(1)).select(any(), eq("synthetic original input"), any());
    }

    @Test void optedInDecisionKeepsCatalogMemoryAndMonotonicallyExpandsCategories() {
        var decision = installDecision();
        when(decision.select(any(), any(), any())).thenReturn(Optional.of("files"));
        var expand = ToolExecutionRequest.builder().name("list_tools").id("expand")
                .arguments("{\"category\":\"format\"}").build();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(expand)), AiMessage.from("done")));
        var request = request("synthetic original input", "enabled", "steer");
        request.setDecisionAssistEnabled(true);
        orchestrator.handleUserMessage(request, 7L);
        assertEquals(2, modelToolNames.size());
        assertTrue(modelToolNames.get(0).containsAll(List.of("extract_file_text", "read_file", "memory_list", "memory_read", "list_tools")));
        assertFalse(modelToolNames.get(0).contains("doc_set_font"));
        assertTrue(modelToolNames.get(1).containsAll(modelToolNames.get(0)));
        assertTrue(modelToolNames.get(1).contains("doc_set_font"));
        verify(decision, times(1)).select(any(), eq("synthetic original input"), any());
        verify(modelFactory, times(3)).getStreamingChatModel(MODEL); // initial selection + two paid rounds
    }

    /** Patrol 1203-0430: on the China platform (Bailian) decision assistance never runs, even if an old client sends it on. */
    @Test void optedInDecisionNeverRunsWhereItIsUnavailable() {
        var decision = installDecision();
        when(modelFactory.decisionAssistAvailable()).thenReturn(false);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        var request = request("synthetic original input", "enabled", "steer");
        request.setDecisionAssistEnabled(true);
        orchestrator.handleUserMessage(request, 7L);
        verify(decision, never()).select(any(), any(), any());
    }

    @Test void cancelledDecisionCannotStartMainGenerationOrAffectNextRun() throws Exception {
        var decision = installDecision();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var context = new java.util.concurrent.atomic.AtomicReference<DecisionAssistContext>();
        when(decision.select(any(), any(), any())).thenAnswer(inv -> {
            context.set(inv.getArgument(0)); entered.countDown(); await(release); return Optional.of("files");
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        var request = request("old", "old", "steer"); request.setDecisionAssistEnabled(true);
        var thread = new Thread(() -> orchestrator.handleUserMessage(request, 7L)); thread.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        orchestrator.setCancelled(CONV);
        assertTrue(context.get().isCancelled());
        release.countDown(); thread.join(5000);
        assertFalse(thread.isAlive());
        assertTrue(modelRequests.isEmpty());
        orchestrator.handleUserMessage(request("new off", "new", "steer"), 7L);
        assertEquals(1, modelRequests.size());
        assertTrue(modelToolNames.get(0).contains("doc_set_font"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void offSteeringCancelsDecisionAndIsNeverSentToJev(boolean globalDisclosure) throws Exception {
        var decision = installDecision();
        orchestrator.setToolDisclosurePolicy(new ToolDisclosurePolicy(globalDisclosure));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var context = new java.util.concurrent.atomic.AtomicReference<DecisionAssistContext>();
        when(decision.select(any(), any(), any())).thenAnswer(inv -> {
            context.set(inv.getArgument(0)); entered.countDown(); await(release); return Optional.of("files");
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("extract_file_text", "read"))), AiMessage.from("done")));
        var initial = request("initial consent", "initial", "steer"); initial.setDecisionAssistEnabled(true);
        var row = inbox.submit(initial, 7L);
        var thread = new Thread(() -> orchestrator.acceptInboxSubmission(row.getId())); thread.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var next = inbox.submit(request("private steering off", "off", "steer"), 7L);
        orchestrator.acceptInboxSubmission(next.getId());
        assertTrue(context.get().isCancelled());
        release.countDown(); thread.join(5000);
        assertFalse(thread.isAlive());
        verify(decision, times(1)).select(any(), eq("initial consent"), any());
        assertTrue(modelToolNames.stream().allMatch(names -> names.contains("doc_set_font")));
        assertTrue(modelRequests.stream().flatMap(List::stream).anyMatch(m -> text(m).contains("private steering off")));
    }

    @Test void globalDisclosureRemainsUnchangedForOffAndFailedDecisions() {
        var decision = installDecision();
        orchestrator.setToolDisclosurePolicy(new ToolDisclosurePolicy(true));
        when(decision.select(any(), any(), any())).thenReturn(Optional.empty());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        orchestrator.handleUserMessage(request("off", "off", "steer"), 7L);
        var enabled = request("on fallback", "on", "steer"); enabled.setDecisionAssistEnabled(true);
        orchestrator.handleUserMessage(enabled, 7L);
        assertEquals(2, modelToolNames.size());
        assertEquals(modelToolNames.get(0), modelToolNames.get(1));
        assertFalse(modelToolNames.get(0).contains("doc_set_font"));
        verify(decision, times(1)).select(any(), eq("on fallback"), any());
    }

    @Test void queuedRunsUseTheirOwnConsentAndOnlyTheirOwnInput() throws Exception {
        var decision = installDecision();
        when(decision.select(any(), any(), any())).thenReturn(Optional.of("files"));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("extract_file_text"), any(), any())).thenAnswer(inv -> {
            entered.countDown(); await(release); return new ToolRegistry.ToolResult("synthetic file", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("extract_file_text", "read"))), AiMessage.from("first done"),
                AiMessage.from("off done"), AiMessage.from("on done")));
        var first = request("first on", "first", "steer"); first.setDecisionAssistEnabled(true);
        var row = inbox.submit(first, 7L);
        var thread = new Thread(() -> orchestrator.acceptInboxSubmission(row.getId())); thread.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var off = inbox.submit(request("queued off", "off", "queue"), 7L);
        var onRequest = request("queued on", "on", "queue"); onRequest.setDecisionAssistEnabled(true);
        var on = inbox.submit(onRequest, 7L);
        orchestrator.acceptInboxSubmission(off.getId());
        orchestrator.acceptInboxSubmission(on.getId());
        release.countDown(); thread.join(5000);
        assertFalse(thread.isAlive());
        verify(decision, times(1)).select(any(), eq("first on"), any());
        verify(decision, times(1)).select(any(), eq("queued on"), any());
        verify(decision, never()).select(any(), eq("queued off"), any());
        assertEquals(4, modelToolNames.size());
        assertTrue(modelToolNames.get(2).contains("doc_set_font"));
        assertFalse(modelToolNames.get(3).contains("doc_set_font"));
    }

    private void durableRunStates() {
        Map<String, AgentRunStateService.RunState> states = new HashMap<>();
        doAnswer(inv -> { states.put(inv.getArgument(0), new AgentRunStateService.RunState(inv.getArgument(1), 0)); return null; })
                .when(runState).mark(anyString(), any());
        doAnswer(inv -> { states.put(inv.getArgument(0), new AgentRunStateService.RunState(inv.getArgument(1), 0)); return null; })
                .when(runState).mark(anyString(), any(), any(), any());
        doAnswer(inv -> { states.put(inv.getArgument(0), new AgentRunStateService.RunState(AgentRunStateService.RunStatus.INTERRUPTED, 0)); return null; })
                .when(runState).suspendForRestart(anyString(), anyLong(), anyLong());
        when(runState.get(anyString())).thenAnswer(inv -> states.get(inv.getArgument(0)));
    }

    @Test
    void gracefulRestartContinuesNewProcessFromToolResultWithoutRepeatingUserOrTool() {
        durableRunStates();
        var input = request("Revise only clause 2; preserve the exceptions", "restart", "steer");
        var active = new AiAgentController.ContextItem(); active.setId("99"); active.setName("original.docx");
        input.setActiveContext(active);
        var item = inbox.submit(input, 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("Applied once: clause 2; verification token 12345", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("write_clause", "tool-1"))));
        String runId = orchestrator.acceptInboxSubmission(item.getId());
        assertNull(orchestrator.activeRunId(CONV));
        assertEquals(1, orchestrator.pendingRestarts(7L).size());
        assertTrue((boolean) orchestrator.prepareRestart(7L, "quit-1").get("ready"));
        var checkpoint = inbox.restartCheckpoint(item);
        assertTrue(checkpoint.path("messages").asText().contains("verification token 12345"));
        assertTrue(checkpoint.path("messages").asText().contains("preserve the exceptions"));

        // A new service and orchestrator have no previous process's guards, transcript or caches.
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("Verification complete")));
        assertFalse(orchestrator.resumeRestart(CONV, 42L, 100L, 7L), "wrong editor cannot consume checkpoint");
        assertFalse(orchestrator.resumeRestart(CONV, 43L, 99L, 7L));
        assertFalse(orchestrator.resumeRestart(CONV, 42L, 99L, 8L));
        assertNotNull(inbox.restartCheckpoint(item));
        var before = item.getUpdatedAt().minusDays(1);
        item.setUpdatedAt(before);
        assertTrue(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));
        assertTrue(item.getUpdatedAt().isAfter(before), "the resumed turn is the latest one again");
        assertFalse(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));
        assertNull(inbox.restartCheckpoint(item));
        assertEquals(runId, item.getRunId());
        assertEquals(2, modelRequests.size());
        assertTrue(modelRequests.get(1).stream().anyMatch(m -> m instanceof ToolExecutionResultMessage
                && text(m).contains("verification token 12345")));
        verify(tools, times(1)).execute(eq("write_clause"), anyString(), any());
        verify(messageService, times(1)).saveMessage(eq("42"), eq(7L), eq(CONV), eq("USER"), any(), any(), any());
        verify(assembler, times(1)).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** dev-board#2816：重启后接着跑，交办运行仍不读、不套用律师记下的话；普通对话照样套用。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aResumedAssignmentRunNeitherReadsNorAppliesWhatIsKept(boolean assignment) {
        durableRunStates();
        if (assignment) when(messageService.conversationScopeOf(CONV)).thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);
        var keepAsk = mock(com.checkba.service.ai.keep.KeepAskService.class);
        when(keepAsk.kept(any(), any())).thenReturn(List.of("用“贵公司”，不用“贵司”"));
        orchestrator.setKeepAsk(keepAsk);
        var item = inbox.submit(request("写一份函", "restart-kept", "steer"), 7L);
        when(tools.execute(eq("review_files"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("read", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("review_files", "tool-1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertNotNull(inbox.restartCheckpoint(item));

        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        org.mockito.Mockito.clearInvocations(keepAsk);
        orchestrator.setKeepAsk(keepAsk);
        sseEvents.clear();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("<final>请贵司核对。</final>")));
        assertTrue(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        String shown = String.join("", sseEvents);
        assertTrue(shown.contains(assignment ? "请贵司核对" : "请贵公司核对"), shown);
        assertFalse(shown.contains(assignment ? "请贵公司核对" : "请贵司核对"), shown);
        verify(keepAsk, times(assignment ? 0 : 1)).kept(any(), any());
    }

    /** dev-board#2320: a continuation that produced nothing must not say its work was saved. */
    @Test
    void continuationThatFailsWithNothingProducedSavesTheLiveNotice() {
        durableRunStates();
        var active = new AiAgentController.ContextItem(); active.setId("99"); active.setName("original.docx");
        var input = request("Revise only clause 2", "restart-fail", "steer"); input.setActiveContext(active);
        var item = inbox.submit(input, 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("Applied", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("write_clause", "tool-1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        var checkpoint = (com.fasterxml.jackson.databind.node.ObjectNode) inbox.restartCheckpoint(item);
        checkpoint.put("executionLog", "").put("streamContent", "");
        inbox.saveRestartCheckpoint(item.getId(), checkpoint);
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        when(modelFactory.getStreamingChatModel(MODEL)).thenThrow(new IllegalStateException("boom"));

        assertTrue(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));

        String live = AiFailureNotices.text("unknown");
        verify(messageService).upsertAssistantMessage(any(), any(), eq(CONV), any(), eq(live), any(), eq(live));
    }

    /** QA N23 (dev-board#2125): a Charts conversation interrupted by a restart must not be restored into the main pane. */
    @Test
    void scopedConversationIsNotOfferedToTheWorkbenchAfterRestart() {
        durableRunStates();
        var item = inbox.submit(request("Draw the fact timeline", "restart", "steer"), 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-1");
            return new ToolRegistry.ToolResult("Applied once", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("write_clause", "tool-1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, orchestrator.pendingRestarts(7L).size(), "an unscoped chat is offered");
        when(messageService.conversationScopeOf(CONV)).thenReturn("litigation-visual");
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty(), "the Charts panel restores its own conversation");
    }

    @Test
    void preparedExitKeepsNewInputPendingUntilAbort() {
        durableRunStates();
        assertEquals(true, orchestrator.prepareRestart(7L, "empty-exit").get("ready"));
        var pending = inbox.submit(request("new task", "late-input", "steer"), 7L);
        assertNull(orchestrator.acceptInboxSubmission(pending.getId()));
        assertEquals(AgentInboxService.PENDING, pending.getState());
        assertTrue(modelRequests.isEmpty());
        orchestrator.abortRestart(7L, "empty-exit");
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("done")));
        assertNotNull(orchestrator.acceptInboxSubmission(pending.getId()));
        assertEquals(1, modelRequests.size());
    }

    @Test
    void abortAfterCheckpointResumesSameTaskOnceAndLatePrepareCannotSuspendIt() {
        durableRunStates();
        var item = inbox.submit(request("edit", "abort-saved", "steer"), 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-abort");
            return new ToolRegistry.ToolResult("Applied once", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(tool("write_clause", "tool-1")), AiMessage.from("Done")));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, orchestrator.pendingRestarts(7L).size());
        var result = orchestrator.abortRestart(7L, "quit-abort");
        assertEquals(1, result.get("resumed"));
        assertEquals(0, result.get("paused"));
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty());
        assertEquals(true, orchestrator.prepareRestart(7L, "quit-abort").get("aborted"));
        assertEquals(0, orchestrator.abortRestart(7L, "quit-abort").get("resumed"));
        verify(tools, times(1)).execute(eq("write_clause"), anyString(), any());
    }

    @Test
    void failedToolCannotBecomeAutomaticallyResumableAndAbortedAttemptCannotFreezeAgain() {
        durableRunStates();
        var item = inbox.submit(request("edit", "uncertain", "steer"), 7L);
        when(tools.execute(eq("write_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-failed");
            return new ToolRegistry.ToolResult("Timed out waiting for editor ACK; outcome unknown", null, false);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(tool("write_clause", "tool-1")), AiMessage.from("Please inspect the document")));
        orchestrator.acceptInboxSubmission(item.getId());
        assertNull(inbox.restartCheckpoint(item));
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty());
        orchestrator.abortRestart(7L, "quit-aborted");
        assertEquals(true, orchestrator.prepareRestart(7L, "quit-aborted").get("aborted"));
    }

    @Test
    void cancelledAndChangedAccountCheckpointsAreNotResumed() {
        durableRunStates();
        var meter = mock(com.checkba.service.trial.TrialTurnMeter.class);
        when(meter.accountFingerprint()).thenReturn("original-account");
        orchestrator.setTrialTurnMeter(meter);
        var queued = new ArrayList<Runnable>();
        orchestrator.setTurnExecutor(queued::add);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("must not generate")));
        var item = inbox.submit(request("continue task", "cancel-checkpoint", "steer"), 7L);
        orchestrator.acceptInboxSubmission(item.getId());
        orchestrator.prepareRestart(7L, "quit");
        queued.remove(0).run();
        assertNotNull(inbox.restartCheckpoint(item));
        when(meter.accountFingerprint()).thenReturn("other-account");
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty());
        assertFalse(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        when(meter.accountFingerprint()).thenReturn("original-account");
        orchestrator.setCancelled(CONV);
        assertFalse(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        assertTrue(modelRequests.isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"timeout", "cancel"})
    void interruptedFirstSteeringPreparationReturnsUnstartedAttachmentsToPending(String stop) throws Exception {
        orchestrator.attachmentPreparationTimeout = java.time.Duration.ofMillis(300);
        CountDownLatch originalTool = new CountDownLatch(1), releaseTool = new CountDownLatch(1);
        CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1), readDone = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            originalTool.countDown();
            assertTrue(releaseTool.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("original result retained", null, true);
        });
        doAnswer(inv -> {
            String prompt = inv.getArgument(2);
            if ("blocking steering".equals(prompt)) {
                reading.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                try {
                    while (releaseRead.getCount() > 0 && System.nanoTime() < deadline) {
                        try { releaseRead.await(20, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
                    }
                    Thread.interrupted();
                } finally { readDone.countDown(); }
            }
            return new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from(prompt)));
        }).when(assembler).assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(
                AiMessage.from(List.of(tool("read", "first-read"))), AiMessage.from("must not continue")));
        var initial = inbox.submit(request("original", "release-initial", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(initial.getId(), false));
        run.start();
        try {
            assertTrue(originalTool.await(3, TimeUnit.SECONDS));
            var first = inbox.submit(request("blocking steering", "release-blocking", "steer"), 7L);
            var secondRequest = request("unstarted attachment steering", "release-unstarted", "steer");
            var attached = new AiAgentController.ContextItem(); attached.setId("88"); attached.setName("certificate.pdf");
            secondRequest.setContextItems(List.of(attached));
            var second = inbox.submit(secondRequest, 7L);
            releaseTool.countDown();
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            var later = inbox.submit(request("later queued", "release-later", "queue"), 7L);
            if ("cancel".equals(stop)) assertTrue(orchestrator.setCancelled(CONV));
            run.join(3_000);
            assertFalse(run.isAlive());
            assertNull(orchestrator.activeRunId(CONV));
            assertEquals(AgentInboxService.INTERRUPTED, rows.get(first.getId()).getState(),
                    "the started input must not be replayed automatically");
            assertEquals(AgentInboxService.PENDING, rows.get(second.getId()).getState());
            assertNull(rows.get(second.getId()).getRunId());
            assertNull(rows.get(second.getId()).getAppliedSequence());
            assertEquals(List.of(second.getId(), later.getId()), list(CONV, AgentInboxService.PENDING)
                    .stream().map(AgentInboxItem::getId).toList());
            assertEquals("88", inbox.requestOf(rows.get(second.getId())).getContextItems().get(0).getId());
            verify(messageService, never()).saveMessage(any(), any(), eq(CONV), eq("USER"),
                    eq("unstarted attachment steering"), any(), any());
            assertEquals(1, modelRequests.size());
            assertTrue(sseEvents.stream().anyMatch(event -> "cancel".equals(stop)
                    ? event.startsWith("cancelled:") : event.startsWith("error:") && event.contains("CONTEXT_PREPARATION_TIMEOUT")));
        } finally {
            releaseTool.countDown(); releaseRead.countDown();
            assertTrue(readDone.await(3, TimeUnit.SECONDS));
            run.join(3_000);
        }
    }

    @Test
    void webRunsBeyondThePerUserLimitAreQueuedNotRefusedAndStartWhenASlotFrees() throws Exception {
        orchestrator.webAdmissionExecutor = Runnable::run;
        int limit = AgentOrchestrator.WEB_ACTIVE_RUNS_PER_USER;
        CountDownLatch entered = new CountDownLatch(limit), release = new CountDownLatch(1);
        Set<String> toolConversations = ConcurrentHashMap.newKeySet();
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            toolConversations.add(inv.getArgument(2, com.checkba.service.ai.tools.ToolContext.class).conversationId());
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new ToolRegistry.ToolResult("done", null, true);
        });
        // 每个会话：首轮调一次阻塞工具，拿到结果后收尾
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                modelRequests.add(new ArrayList<>(messages));
                boolean toolDone = messages.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
                AiMessage reply = toolDone ? AiMessage.from("done") : AiMessage.from(List.of(tool("read", "r-" + messages.size())));
                if (reply.text() != null) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }
        });
        List<Thread> runs = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            var item = inbox.submit(webRequest("conv-web-" + i, "web-" + i), 7L);
            Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(item.getId()));
            runs.add(run);
            run.start();
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "前 " + limit + " 个网页轮次应当都已起跑");

        var extra = inbox.submit(webRequest("conv-web-extra", "web-extra"), 7L);
        assertNull(orchestrator.acceptInboxSubmission(extra.getId()), "超出上限：排队而不是起跑");
        assertEquals(AgentInboxService.PENDING, rows.get(extra.getId()).getState(), "排队条目留在 inbox，不报错不丢");
        assertNull(orchestrator.activeRunId("conv-web-extra"));

        // 别的用户、或桌面会话不受这个用户的网页名额影响
        when(members.hasReadPermission(42L, 8L)).thenReturn(true);
        var otherUser = inbox.submit(webRequest("conv-web-other-user", "web-other"), 8L);
        Thread other = new Thread(() -> orchestrator.acceptInboxSubmission(otherUser.getId()));
        other.start();
        var desktop = request("desktop", "desk-1", "steer");
        desktop.setConversationId("conv-desktop");
        var desktopItem = inbox.submit(desktop, 7L);
        Thread desk = new Thread(() -> orchestrator.acceptInboxSubmission(desktopItem.getId()));
        desk.start();

        release.countDown();
        for (Thread run : runs) run.join(5000);
        other.join(5000);
        desk.join(5000);
        long deadline = System.currentTimeMillis() + 5000;
        while (!toolConversations.contains("conv-web-extra") && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(toolConversations.contains("conv-web-extra"), "腾出名额后排队条目应自动起跑");
        assertEquals(AgentInboxService.APPLIED, rows.get(extra.getId()).getState());
        assertTrue(toolConversations.contains("conv-web-other-user"));
        assertTrue(toolConversations.contains("conv-desktop"));
    }

    private static AiAgentController.AgentChatRequest webRequest(String conversationId, String key) {
        AiAgentController.AgentChatRequest r = request("web turn " + key, key, "steer");
        r.setConversationId(conversationId);
        r.setClientCapability("web");
        return r;
    }

    private StreamingChatLanguageModel scripted(AiMessage... script) {
        AtomicInteger call = new AtomicInteger();
        return new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                complete(messages, handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                modelToolNames.add(specifications.stream().map(ToolSpecification::name).toList());
                complete(messages, handler);
            }
            private void complete(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                modelRequests.add(new ArrayList<>(messages));
                AiMessage reply = script[Math.min(call.getAndIncrement(), script.length - 1)];
                if (reply.text() != null && !reply.text().isEmpty()) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }
        };
    }

    private AgentInboxItemRepository inMemoryRepository() {
        AgentInboxItemRepository repo = mock(AgentInboxItemRepository.class);
        when(repo.saveAndFlush(any())).thenAnswer(inv -> save(inv.getArgument(0)));
        when(repo.save(any())).thenAnswer(inv -> save(inv.getArgument(0)));
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.getArgument(0))));
        when(repo.findConversationIdById(anyString())).thenAnswer(inv ->
                Optional.ofNullable(rows.get(inv.getArgument(0))).map(AgentInboxItem::getConversationId));
        when(repo.findByConversationIdOrderByPositionAscCreatedAtAsc(anyString()))
                .thenAnswer(inv -> list(inv.getArgument(0), null));
        when(repo.findByConversationIdAndStateOrderByPositionAscCreatedAtAsc(anyString(), anyString()))
                .thenAnswer(inv -> list(inv.getArgument(0), inv.getArgument(1)));
        when(repo.findByConversationIdAndUserIdAndClientRequestId(anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> rows.values().stream().filter(i ->
                        Objects.equals(i.getConversationId(), inv.getArgument(0))
                                && Objects.equals(i.getUserId(), inv.getArgument(1))
                                && Objects.equals(i.getClientRequestId(), inv.getArgument(2))).findFirst());
        when(repo.findRestartCheckpoints(anyLong())).thenAnswer(inv -> rows.values().stream()
                .filter(row -> Objects.equals(row.getUserId(), inv.getArgument(0))
                        && (row.getRequestJson().contains("_restartCheckpoint") || row.getRequestJson().contains("_remoteCheckpoint"))).toList());
        when(repo.findRemoteCheckpoints()).thenAnswer(inv -> rows.values().stream().filter(row -> row.getRequestJson().contains("_remoteCheckpoint")).toList());
        when(repo.findByState(anyString())).thenAnswer(inv -> rows.values().stream().filter(row -> Objects.equals(row.getState(), inv.getArgument(0))).toList());
        when(repo.findByRunIdAndState(anyString(), anyString())).thenAnswer(inv -> rows.values().stream()
                .filter(row -> Objects.equals(row.getRunId(), inv.getArgument(0))
                        && Objects.equals(row.getState(), inv.getArgument(1))).toList());
        return repo;
    }

    private AgentInboxItem save(AgentInboxItem item) { rows.put(item.getId(), item); return item; }
    private List<AgentInboxItem> list(String conv, String state) {
        return rows.values().stream().filter(i -> Objects.equals(conv, i.getConversationId()))
                .filter(i -> state == null || Objects.equals(state, i.getState()))
                .sorted(Comparator.comparing(AgentInboxItem::getPosition)).toList();
    }
    /**
     * #3050 第八轮 B5：纠正一轮（列事项 / 口头说建好 / 记住）之后最后一轮为空，又没有金额、法条说明时，
     * 第一轮已经流给律师看的正文照样要存下。
     */
    @Test
    void textShownBeforeACorrectionIsSavedWhenTheLastRoundIsEmptyAndNothingElseIsNoted() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.hasTool(AgentOrchestrator.TASK_LIST_TOOL)).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        AiMessage empty = AiMessage.from(List.of(tool("final", "f")));
        String listed = "1. 提交证据目录；2. 准备庭审。";
        plainTurn("b5-relist", "现在所有事项按日期列一下", scripted(AiMessage.from(listed), empty));
        assertShownTextKept(listed);
        String claimed = "已新建文件《催款函》。";
        plainTurn("b5-claim", "新建一份催款函文件", scripted(AiMessage.from(claimed), empty));
        assertShownTextKept(claimed);
        String remembered = "好的，已记住。";
        plainTurn("b5-remember", "记住对方财务姓周", scripted(AiMessage.from(remembered), empty));
        assertShownTextKept(remembered);
    }

    /**
     * #3050 第八轮 B5：第一轮流式途中按节流存过一次（只有前半段），纠正之后最后一轮为空。
     * 最后存下的必须是完整的第一轮，不能退回那次前半段的保存。
     */
    @Test
    void aHalfwayStreamingSaveNeverReplacesTheFullTextAfterACorrection() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        orchestrator.partialSaveIntervalMs = 50;   // 等过间隔再来第一块：存一次；第二块紧跟着来，不再存
        String head = "已新建文件《催款函》。";
        String tail = "违约金合计30,660元。";
        AtomicInteger call = new AtomicInteger();
        StreamingChatLanguageModel twoChunks = new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                answer(handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications,
                                           StreamingResponseHandler<AiMessage> handler) {
                answer(handler);
            }
            private void answer(StreamingResponseHandler<AiMessage> handler) {
                if (call.getAndIncrement() == 0) {
                    try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    handler.onNext(head);
                    handler.onNext(tail);
                    handler.onComplete(Response.from(AiMessage.from(head + tail)));
                } else {
                    handler.onComplete(Response.from(AiMessage.from(List.of(tool("final", "f")))));
                }
            }
        };
        plainTurn("b5-partial", "新建一份催款函文件，再算一下违约金", twoChunks);
        var saved = mockingDetails(messageService).getInvocations().stream().filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class)).toList();
        assertTrue(saved.stream().anyMatch(s -> s.contains(head) && !s.contains(tail)), "a halfway save happened: " + saved);
        assertTrue(saved.get(saved.size() - 1).contains(head + tail), "the last save holds the whole first round: " + saved);
    }

    /**
     * #3050 B5 复核：工具轮之后其余纠正轮（这里是算式复核）也要把流出的正文并进执行日志、作废先前的保存，
     * 否则最后一轮为空时落库退回工具轮那次中间保存，纠正前那段正文丢失。
     */
    @Test
    void textShownBeforeAFiguresReminderAfterAToolRoundIsSavedWhenTheLastRoundIsEmpty() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        String shown = "经初步核查，张三未持有甲公司股权（持股比例 0%）。";
        plainTurn("b5-figures", "查询甲公司的股权穿透情况，张三是否持有甲公司股权？", scripted(
                AiMessage.from(List.of(tool("read_file", "r1"))),
                AiMessage.from(shown),
                AiMessage.from(List.of(tool("final", "f")))));
        assertEquals(3, modelRequests.size(), "the 0% answer drew one corrective round");
        String last = savedTexts().get(savedTexts().size() - 1);
        assertTrue(last.contains(shown), "the text shown before the correction is saved: " + last);
        assertTrue(last.indexOf("<process") < last.indexOf(shown), "kept in the order it was shown: " + last);
    }

    /**
     * #3050 B5 复核：纠正轮先说一句再调工具（原生调用），增量保存与最后保存都按实时顺序：
     * 第一轮 → 纠正轮的话 → 过程卡，各出现一次。
     */
    @Test
    void textBeforeANativeToolCallInACorrectiveRoundIsSavedInTheOrderItWasShown() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        String first = "已新建文件《催款函》。";
        String second = "抱歉，刚才尚未落盘，现在为您实际创建文件。";
        plainTurn("b5-order-native", "新建一份催款函文件", scripted(
                AiMessage.from(first),
                AiMessage.from(second, List.of(tool("create_file", "c1"))),
                AiMessage.from(List.of(tool("final", "f")))));
        assertSavedInShownOrder(first, second, "create_file(");
    }

    /** 同上，XML 文字调用的那一路：模型写在正文里的调用只留过程卡那一份。 */
    @Test
    void textBeforeAnXmlToolCallInACorrectiveRoundIsSavedInTheOrderItWasShown() {
        when(tools.isReadOnlyTool(any())).thenReturn(true);
        when(tools.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult("ok", null, true));
        when(xml.containsToolCall(anyString())).thenAnswer(inv -> inv.getArgument(0, String.class).contains("<tool_code>"));
        when(xml.extractProcessName(anyString())).thenReturn(Optional.empty());
        when(xml.parse(anyString())).thenReturn(List.of(new XmlToolCallParser.ParsedCall("create_file", "{}", "create_file()")));
        String first = "已新建文件《催款函》。";
        String second = "抱歉，刚才尚未落盘，现在为您实际创建文件。";
        plainTurn("b5-order-xml", "新建一份催款函文件", scripted(
                AiMessage.from(first),
                AiMessage.from(second + "<tool_code>create_file()</tool_code>"),
                AiMessage.from(List.of(tool("final", "f")))));
        assertSavedInShownOrder(first, second, "create_file(");
    }

    private void assertSavedInShownOrder(String first, String second, String call) {
        StringBuilder streamed = new StringBuilder();
        for (String e : sseEvents) if (e.startsWith("text_delta:")) streamed.append(cn.hutool.json.JSONUtil.parseObj(e.substring("text_delta:".length())).getStr("content", ""));
        String live = streamed.toString();
        assertTrue(live.indexOf(first) >= 0 && live.indexOf(first) < live.indexOf(second)
                && live.indexOf(second) < live.indexOf(call), "shown live in this order: " + live);
        List<String> saved = savedTexts();
        assertFalse(saved.isEmpty());
        boolean sawTool = false;
        for (String s : saved) {
            assertEquals(1, s.split(java.util.regex.Pattern.quote(first), -1).length - 1, "the first round once: " + saved);
            if (!s.contains(call)) continue;
            sawTool = true;
            assertEquals(1, s.split(java.util.regex.Pattern.quote(second), -1).length - 1, "the corrective text once: " + saved);
            assertEquals(1, s.split(java.util.regex.Pattern.quote(call), -1).length - 1, "the call once: " + saved);
            assertTrue(s.indexOf(first) < s.indexOf(second) && s.indexOf(second) < s.indexOf(call),
                    "saved in the order it was shown: " + s);
        }
        assertTrue(sawTool, "a save after the tool ran: " + saved);
        String last = saved.get(saved.size() - 1);
        assertTrue(last.contains(second) && last.contains(call), "the last save holds the corrective round: " + last);
    }

    private List<String> savedTexts() {
        return mockingDetails(messageService).getInvocations().stream().filter(i -> i.getMethod().getName().equals("upsertAssistantMessage"))
                .map(i -> i.getArgument(4, String.class)).toList();
    }

    /** 一轮普通对话（不看收尾提醒），模型由调用方给。 */
    private void plainTurn(String key, String said, StreamingChatLanguageModel model) {
        if (FileReadLedger.given(CONV) != null) FileReadLedger.given(CONV).clear();
        orchestrator.matterAmounts = matterWith(true);
        sseEvents.clear();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        clearInvocations(messageService);
        orchestrator.acceptInboxSubmission(inbox.submit(request(said, key, "steer"), 7L).getId());
    }

    private static ToolExecutionRequest tool(String name, String id) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }
    private static AiAgentController.AgentChatRequest request(String message, String key, String mode) {
        AiAgentController.AgentChatRequest r = new AiAgentController.AgentChatRequest();
        r.setProjectId(42L); r.setConversationId(CONV); r.setMessage(message); r.setModel(MODEL);
        r.setClientRequestId(key); r.setSubmissionMode(mode); return r;
    }
    private static String text(ChatMessage message) {
        try { return message.text() == null ? "" : message.text(); }
        catch (Exception e) { return ""; }
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    private int indexOfEvent(String name, String contains) {
        for (int i = 0; i < sseEvents.size(); i++) {
            if (sseEvents.get(i).startsWith(name + ":") && sseEvents.get(i).contains(contains)) return i;
        }
        return -1;
    }

    /** 真收件箱：卡没点、另说了别的，挂起的调用从库里清掉；历史里的旧编号再答一次也不执行（dev-board#2588）。 */
    @Test
    void anotherMessageDropsTheStoredCardAndItsIdIsWorthNothingAfterwards() {
        when(tools.requiresConfirmation("move_to_trash")).thenReturn(true);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("move_to_trash", "t1"))));
        AgentInboxItem first = inbox.submit(request("delete it", "drop-1", "steer"), 7L);
        orchestrator.acceptInboxSubmission(first.getId());
        String stored = rows.get(first.getId()).getRequestJson();
        assertTrue(stored.contains("_pendingCallQuestionId"), stored);
        String id = cn.hutool.json.JSONUtil.parseObj(stored).getStr("_pendingCallQuestionId");

        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("ok")));
        orchestrator.acceptInboxSubmission(inbox.submit(request("something else", "drop-2", "steer"), 7L).getId());
        assertFalse(rows.get(first.getId()).getRequestJson().contains("_pendingCall"));
        verify(messageService).saveMessage("42", 7L, CONV, "ASSISTANT", "已取消「move_to_trash」，没有执行。");

        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("ok")));
        orchestrator.acceptInboxSubmission(inbox.submit(request("<ask_user_answer id=\"" + id
                + "\">\nQuestion: q\nSelected:\n- 执行\n</ask_user_answer>", "drop-3", "steer"), 7L).getId());
        verify(tools, never()).execute(eq("move_to_trash"), any(), any());
    }

    /** 排队等线程时助理被真删，这一条已经不在库里了：不跑，也不留一个永远「在跑」的会话。 */
    @Test
    void aTurnWhoseMessageWasDeletedBeforeItGotAThreadEndsCleanly() {
        var queued = new java.util.ArrayList<Runnable>();
        orchestrator.setTurnExecutor(queued::add);
        AgentInboxItem item = inbox.submit(request("first", "deleted-row", "steer"), 7L);
        orchestrator.acceptInboxSubmission(item.getId());
        assertTrue(orchestrator.hasActiveRun(CONV));
        rows.remove(item.getId());
        queued.get(0).run();
        assertFalse(orchestrator.hasActiveRun(CONV));
        assertTrue(modelRequests.isEmpty());
    }

    @Test
    void cancellingAProjectsRunsStopsOnlyThatProjects() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("read-result", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))),
                AiMessage.from("should not be reached")));
        AgentInboxItem item = inbox.submit(request("first", "project-run", "steer"), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(item.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var chats = new com.checkba.service.assistant.AssistantChats(orchestrator, inbox);
        chats.stop(43L);
        chats.stop(null);
        assertFalse(orchestrator.isCancelled(CONV));
        Thread stop = new Thread(() -> chats.stop(42L));
        stop.start();
        for (int i = 0; i < 500 && !orchestrator.isCancelled(CONV); i++) Thread.sleep(10);
        assertTrue(orchestrator.isCancelled(CONV));
        assertTrue(stop.isAlive(), "waits for the turn to end");
        release.countDown();
        stop.join(5000);
        assertFalse(stop.isAlive());
        assertFalse(orchestrator.hasActiveRun(CONV));
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(1, modelRequests.size(), "nothing more is paid for");
    }

    /** Suspends a turn whose tool read a file, then starts a new process, as a restart of the app does. */
    private com.checkba.model.entity.AgentInboxItem suspendedAfterReading() {
        durableRunStates();
        var item = inbox.submit(request("Summarise the contract", "marked", "steer"), 7L);
        when(tools.execute(eq("read_clause"), anyString(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-marked");
            return new ToolRegistry.ToolResult("Party A is Synthetic Holdings", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("read_clause", "tool-1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertNotNull(inbox.restartCheckpoint(item));
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("Done")));
        return item;
    }

    @Test
    void aTurnIsNotContinuedWhenAFileWasKeptFromTheAiAfterItBegan() {
        var item = suspendedAfterReading();
        when(fileAccess.projectsMarkedSince(item.getCreatedAt())).thenReturn(List.of(42L));
        assertThrows(AgentOrchestrator.MarkedSinceRestart.class, () -> orchestrator.resumeRestart(CONV, 42L, null, 7L));
        assertEquals(1, modelRequests.size(), "what was read before does not go out again");
        assertNull(inbox.restartCheckpoint(item));
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty());
        when(fileAccess.projectsMarkedSince(any())).thenReturn(List.of());
        assertFalse(orchestrator.resumeRestart(CONV, 42L, null, 7L), "changing the mark back does not bring it back");
    }

    @Test
    void aMarkInAProjectTheUserCannotReadDoesNotStopTheTurn() {
        var item = suspendedAfterReading();
        when(fileAccess.projectsMarkedSince(item.getCreatedAt())).thenReturn(List.of(43L));
        assertTrue(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        assertEquals(2, modelRequests.size());
    }

    @Test
    void theClientIsToldWhyATurnWasNotContinued() {
        var stopped = mock(AgentOrchestrator.class);
        when(stopped.resumeRestart(CONV, 42L, null, 7L)).thenThrow(new AgentOrchestrator.MarkedSinceRestart());
        try (var auth = org.mockito.Mockito.mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("s")).thenReturn(7L);
            assertEquals(Map.of("resumed", false, "reason", "ai_blocked"), new com.checkba.controller.ai.AgentRestartController(stopped)
                    .resume("s", new com.checkba.controller.ai.AgentRestartController.Resume(CONV, 42L, null)));
        }
    }

    private static AiAgentController.AgentChatRequest remote(AiAgentController.AgentChatRequest r) {
        r.setRemoteReadOnly(true);
        return r;
    }

    /** 每次工具执行时，那一轮是不是远程的（dev-board#1918）。第一次执行卡住，直到放行。 */
    private List<Boolean> remoteFlagsOfRead(CountDownLatch entered, CountDownLatch release) {
        var flags = new CopyOnWriteArrayList<Boolean>();
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            flags.add(inv.getArgument(2, com.checkba.service.ai.tools.ToolContext.class).remoteReadOnly());
            if (flags.size() == 1) { entered.countDown(); await(release); }
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        return flags;
    }

    /** 电脑上正在跑时手机来一句（或反过来）：不并进正在跑的那一轮，等它结束后自己起一轮，各守各的限制。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,steer", "false,queue", "true,steer", "true,queue"})
    void aRemoteMessageAndADesktopMessageNeverShareATurn(boolean firstIsRemote, String mode) throws Exception {
        var caps = new ClientCapabilityService();
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "clientCapabilities", caps);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Boolean> flags = remoteFlagsOfRead(entered, release);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))),
                AiMessage.from(List.of(tool("read", "r2"))), AiMessage.from("one done"),
                AiMessage.from(List.of(tool("read", "r3"))), AiMessage.from("two done")));
        var desktop = withOpenDocument(request("desktop", "mix-desktop", mode));
        var phone = remote(request("phone", "mix-phone", mode));
        phone.setClientCapability("none");
        AgentInboxItem first = inbox.submit(firstIsRemote ? phone : desktop, 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AgentInboxItem second = inbox.submit(firstIsRemote ? desktop : phone, 7L);
        orchestrator.acceptInboxSubmission(second.getId());
        assertEquals(firstIsRemote ? AgentInboxService.PENDING : AgentInboxService.REMOTE_PENDING, second.getState());
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(List.of(firstIsRemote, firstIsRemote, !firstIsRemote), flags);
        assertEquals(5, modelRequests.size());
        assertEquals(AgentInboxService.APPLIED, second.getState());
        assertNotEquals(rows.get(first.getId()).getRunId(), rows.get(second.getId()).getRunId());
        assertEquals(firstIsRemote ? ClientCapabilityService.Capability.LOWA : ClientCapabilityService.Capability.NONE, caps.capabilityOf(CONV));
        verify(tools, times(firstIsRemote ? 3 : 2)).remoteTurnSpecifications(CONV, false);
    }

    /** 手机上连发两句：第二句照常并进来，还是只读，也不带电脑上开着的文档。 */
    @Test
    void steeringARemoteTurnKeepsItRemote() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Boolean> flags = remoteFlagsOfRead(entered, release);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))),
                AiMessage.from(List.of(tool("read", "r2"))), AiMessage.from("done")));
        AgentInboxItem first = inbox.submit(remote(request("one", "rs-1", "steer")), 7L);
        Thread run = new Thread(() -> orchestrator.acceptInboxSubmission(first.getId()));
        run.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AgentInboxItem second = inbox.submit(remote(withOpenDocument(request("two", "rs-2", "steer"))), 7L);
        release.countDown();
        run.join(5000);
        assertFalse(run.isAlive());
        assertEquals(List.of(true, true), flags);
        assertEquals(rows.get(first.getId()).getRunId(), rows.get(second.getId()).getRunId());
        verify(tools, never()).getAllSpecifications(any(), any());
        var active = org.mockito.ArgumentCaptor.forClass(AiAgentController.ContextItem.class);
        verify(assembler, times(2)).assemble(any(), any(), any(), any(), active.capture(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(Arrays.asList(null, null), active.getAllValues());
    }

    /** 还没起跑时应用重启：从库里读回来的那一条仍是只读。 */
    @Test
    void aQueuedRemoteMessageIsStillRemoteAfterARestart() {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(0);
        AgentInboxItem item = inbox.submit(remote(request("later", "rq-1", "queue")), 7L);
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        List<Boolean> flags = remoteFlagsOfRead(entered, release);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(List.of(tool("read", "r1"))), AiMessage.from("done")));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(List.of(true), flags);
    }

    /** 跑到一半应用重启，续跑的仍是只读；不拿电脑上此刻开着的文档核对。 */
    @Test
    void aRestartedRemoteTurnIsStillRemote() {
        durableRunStates();
        AgentInboxItem item = inbox.submit(remote(request("look", "rr-1", "steer")), 7L);
        when(tools.execute(eq("look"), any(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-remote");
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("look", "t1"))));
        orchestrator.acceptInboxSubmission(item.getId());
        assertEquals(1, orchestrator.pendingRestarts(7L).size());

        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        List<Boolean> flags = remoteFlagsOfRead(new CountDownLatch(1), new CountDownLatch(0));
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("read", "t2")), AiMessage.from("done")));
        assertTrue(orchestrator.resumeRestart(CONV, 42L, 99L, 7L));
        assertEquals(List.of(true), flags);
        verify(tools, never()).getAllSpecifications(any(), any());
        verifyNoInteractions((MemoryPipelineService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "memoryPipelineService"),
                (com.checkba.version.WorkSessionService) org.springframework.test.util.ReflectionTestUtils.getField(orchestrator, "workSessionService"));
    }

    /** 电脑上弹的确认卡在手机上点「执行」：不执行，模型被告知要在电脑上做。 */
    @Test
    void approvingADesktopCardRemotelyDoesNotRunIt() {
        String refusal = com.checkba.service.mobile.RemoteTurnPolicy.toolRefusal();
        when(tools.remoteTurnRefusal("move_to_trash")).thenReturn(refusal);
        when(tools.requiresConfirmation("move_to_trash")).thenReturn(true);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("move_to_trash", "t1"))));
        AgentInboxItem first = inbox.submit(request("delete it", "card-1", "steer"), 7L);
        orchestrator.acceptInboxSubmission(first.getId());
        String id = cn.hutool.json.JSONUtil.parseObj(rows.get(first.getId()).getRequestJson()).getStr("_pendingCallQuestionId");
        assertNotNull(id);
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from("ok")));
        orchestrator.acceptInboxSubmission(inbox.submit(remote(request("<ask_user_answer id=\"" + id
                + "\">\nQuestion: q\nSelected:\n- 执行\n</ask_user_answer>", "card-2", "steer")), 7L).getId());
        verify(tools, never()).execute(eq("move_to_trash"), any(), any());
        assertTrue(modelRequests.get(1).stream().anyMatch(m -> text(m).contains(com.checkba.service.mobile.RemoteTurnPolicy.refusal())));
    }

    /** 0.98.1 及更早的版本领消息时问的两件事：状态是不是 pending，有没有 _restartCheckpoint。 */
    private boolean anOlderVersionWouldRun(AgentInboxItem row) {
        return "pending".equals(row.getState()) || row.getRequestJson().contains("_restartCheckpoint");
    }

    @Test
    void anOlderVersionFindsNoRemoteMessageToRunButThisOneDoes() {
        durableRunStates();
        AgentInboxItem queued = inbox.submit(remote(request("later", "old-1", "queue")), 7L);
        assertFalse(anOlderVersionWouldRun(queued));
        assertTrue(anOlderVersionWouldRun(inbox.submit(request("typed here", "old-2", "queue"), 7L)));
        assertEquals("pending", inbox.snapshot(CONV).items().get(0).state(), "what clients see does not change");
        rows.clear();

        AgentInboxItem cut = inbox.submit(remote(request("look", "old-3", "steer")), 7L);
        when(tools.execute(eq("look"), any(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-old");
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("look", "t1"))));
        orchestrator.acceptInboxSubmission(cut.getId());
        assertTrue(rows.get(cut.getId()).getRequestJson().contains("_remoteCheckpoint"));
        assertFalse(anOlderVersionWouldRun(rows.get(cut.getId())));
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        assertEquals(1, orchestrator.pendingRestarts(7L).size());
    }

    /** 关开关、退出、换账户：手机发起的停掉、排队的和断点的作废；电脑自己发起的照常。 */
    @Test
    void stoppingRemoteTurnsLeavesTheDesktopsOwnAlone() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        when(tools.execute(eq("read"), any(), any())).thenAnswer(inv -> {
            entered.countDown();
            await(release);
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        // 两段对话同时用它，所以按收到的内容答：刚拿到工具结果就写完，否则先读一次
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, List.of(), handler);
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> specifications, StreamingResponseHandler<AiMessage> handler) {
                modelRequests.add(new ArrayList<>(messages));
                boolean read = messages.get(messages.size() - 1) instanceof dev.langchain4j.data.message.ToolExecutionResultMessage;
                handler.onComplete(Response.from(read ? AiMessage.from("done") : AiMessage.from(List.of(tool("read", "r1")))));
            }
        });
        var there = remote(request("from phone", "stop-1", "queue"));
        there.setConversationId("phone-chat");
        AgentInboxItem phone = inbox.submit(there, 7L), desktop = inbox.submit(request("typed here", "stop-2", "queue"), 7L);
        Thread a = new Thread(() -> orchestrator.acceptInboxSubmission(phone.getId())), b = new Thread(() -> orchestrator.acceptInboxSubmission(desktop.getId()));
        a.start();
        b.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AgentInboxItem waitingHere = inbox.submit(remote(request("queued behind the desktop", "stop-3", "queue")), 7L);
        var idle = remote(request("never ran", "stop-4", "queue"));
        idle.setConversationId("idle-chat");
        AgentInboxItem never = inbox.submit(idle, 7L);
        AgentInboxItem typed = inbox.submit(request("typed next", "stop-5", "queue"), 7L);

        Thread stop = new Thread(() -> orchestrator.stopRemoteTurns());
        stop.start();
        for (int i = 0; i < 500 && !orchestrator.isCancelled("phone-chat"); i++) Thread.sleep(10);
        assertTrue(orchestrator.isCancelled("phone-chat"));
        assertFalse(orchestrator.isCancelled(CONV));
        release.countDown();
        for (Thread t : List.of(stop, a, b)) { t.join(5000); assertFalse(t.isAlive()); }
        assertFalse(AgentInboxService.isPending(rows.get(waitingHere.getId())));
        assertFalse(AgentInboxService.isPending(rows.get(never.getId())));
        assertNotEquals(AgentInboxService.APPLIED, rows.get(waitingHere.getId()).getState());
        assertEquals(AgentInboxService.APPLIED, rows.get(typed.getId()).getState(), "the desktop's own queue still runs");
        assertEquals(5, modelRequests.size(), "one for the stopped phone turn, two each for the desktop's");
    }

    @Test
    void stoppingRemoteTurnsAlsoDropsTheOnesCutByARestart() {
        durableRunStates();
        AgentInboxItem cut = inbox.submit(remote(request("look", "stop-6", "steer")), 7L);
        when(tools.execute(eq("look"), any(), any())).thenAnswer(inv -> {
            orchestrator.prepareRestart(7L, "quit-stop");
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        when(modelFactory.getStreamingChatModel(MODEL)).thenReturn(scripted(AiMessage.from(tool("look", "t1"))));
        orchestrator.acceptInboxSubmission(cut.getId());
        inbox = new AgentInboxService(repository, sse, runState);
        orchestrator = newProcess();
        assertEquals(1, orchestrator.pendingRestarts(7L).size());
        orchestrator.stopRemoteTurns();
        assertTrue(orchestrator.pendingRestarts(7L).isEmpty());
        assertFalse(orchestrator.resumeRestart(CONV, 42L, null, 7L));
        assertEquals(1, modelRequests.size());
    }
}
