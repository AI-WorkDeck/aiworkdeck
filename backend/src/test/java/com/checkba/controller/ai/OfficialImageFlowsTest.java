// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.config.AiModelProperties;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.ImageAssetGeneration;
import com.checkba.repository.ImageAssetGenerationRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.TodoListService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.ai.subagent.SubAgentService;
import com.checkba.service.ai.tools.GeneratedFileLocation;
import com.checkba.service.ai.tools.ImageAssetTools;
import com.checkba.service.ai.tools.PptxMissingPagesService;
import com.checkba.service.ai.tools.PptxTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.pack.NativePackService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * End-to-end backend tests for INTERFACE.md Section 7:
 * pptx_generate, POST /api/agent/ppt/generate, POST /api/agent/ppt/retry-missing,
 * image_generate_asset, pptx_outline, pptx_export_editable, and EditorBridgeService.
 * Every scenario strictly asserts Official AI channel is invoked 0 times or exactly 1 time.
 */
class OfficialImageFlowsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Long USER_ID = 42L;
    private static final Long PROJECT_ID = 100L;
    private static final String CONV_ID = "conv-official-img-1";
    private static final String SESSION_ID = "sess-official-img-test";

    private MutableClock clock;
    private Map<String, String> db;
    private OwnAiAccounts accounts;
    private OwnAiSelection selection;
    private OwnAiRouting routing;
    private OfficialImagePermits permits;

    private ChatModelFactory chatModelFactory;
    /** One entry per balance check: whether it looked at official AI (outside that scope the check passes unread). */
    private final List<Boolean> balanceCheckedOnOfficial = new java.util.ArrayList<>();
    private PptxTools pptxToolsMock;
    private PptxMissingPagesService missingPagesMock;
    private ProjectMemberService memberService;
    private ProjectAiMessageService messageService;
    private ProjectFileAccessService fileAccess;
    private SseEmitterService sseEmitterService;
    private AiAgentController controller;

    private ListAppender<ILoggingEvent> logAppender;
    private Level previousRootLevel;
    private Object previousSessionService;
    private Object previousLocalIdentityService;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        MutableClock(Instant init) { this.now = new AtomicReference<>(init); }
        void advance(Duration d) { now.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        ));
        selection = new OwnAiSelection(accounts, settings, true);
        routing = new OwnAiRouting(accounts, selection);
        permits = new OfficialImagePermits(clock, accounts, selection);

        chatModelFactory = mock(ChatModelFactory.class);
        doAnswer(inv -> balanceCheckedOnOfficial.add(OfficialImagePermits.isOfficialAuthorizedOnThread()))
                .when(chatModelFactory).ensurePaidAccess(any());
        pptxToolsMock = mock(PptxTools.class);
        missingPagesMock = mock(PptxMissingPagesService.class);
        memberService = mock(ProjectMemberService.class);
        messageService = mock(ProjectAiMessageService.class);
        fileAccess = mock(ProjectFileAccessService.class);
        sseEmitterService = mock(SseEmitterService.class);

        when(memberService.hasWritePermission(PROJECT_ID, USER_ID)).thenReturn(true);
        when(fileAccess.isClient(PROJECT_ID, USER_ID)).thenReturn(false);
        when(messageService.canUseConversation(CONV_ID, USER_ID)).thenReturn(true);
        when(messageService.canUseConversation("conv-other", USER_ID)).thenReturn(true);
        when(missingPagesMock.serviceProjectOf(PROJECT_ID, 555L)).thenReturn("svc-proj-555");

        // Wire staticUserSessionService on AuthController for test session resolution
        previousSessionService = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        previousLocalIdentityService = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        com.checkba.service.UserSessionService userSessionService = mock(com.checkba.service.UserSessionService.class);
        when(userSessionService.resolveUserId(SESSION_ID)).thenReturn(USER_ID);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", userSessionService);

        controller = new AiAgentController(
                sseEmitterService,
                mock(AgentOrchestrator.class),
                messageService,
                mock(BackgroundTaskService.class),
                pptxToolsMock,
                mock(TodoListService.class),
                mock(AgentRunStateService.class),
                memberService,
                mock(ClientCapabilityService.class),
                mock(SubAgentService.class),
                mock(AgentInboxService.class),
                chatModelFactory,
                fileAccess,
                mock(com.checkba.service.ai.ChatTurnGuard.class)
        );
        ReflectionTestUtils.setField(controller, "pptxMissingPagesService", missingPagesMock);
        ReflectionTestUtils.setField(controller, "taskExecutor", (Executor) Runnable::run);
        ReflectionTestUtils.setField(controller, "ownAiRouting", routing);
        ReflectionTestUtils.setField(controller, "officialImagePermits", permits);

        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        previousRootLevel = root.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        root.setLevel(Level.DEBUG);
        root.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
        OfficialImageConfirmation.withdrawReplay(CONV_ID);
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", previousSessionService);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", previousLocalIdentityService);
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logAppender);
        root.setLevel(previousRootLevel);
        if (logAppender != null) logAppender.stop();
    }

    private AiAgentController.PptGenerationRequest deckReq(String topic, String permit) {
        AiAgentController.PptGenerationRequest r = new AiAgentController.PptGenerationRequest();
        r.setTopic(topic);
        r.setProjectId(PROJECT_ID);
        r.setParentId(0L);
        r.setFileName("deck");
        r.setStyle("简约");
        r.setLanguage("zh");
        r.setConversationId(CONV_ID);
        r.setExportEditable(false);
        r.setOfficialPermit(permit);
        return r;
    }

    private AiAgentController.PptRetryRequest retryReq(Long fileId, String permit) {
        AiAgentController.PptRetryRequest r = new AiAgentController.PptRetryRequest();
        r.setConversationId(CONV_ID);
        r.setProjectId(PROJECT_ID);
        r.setFileId(fileId);
        r.setExportEditable(false);
        r.setLanguage("zh");
        r.setOfficialPermit(permit);
        return r;
    }

    private PptxTools realPptxTools(PptxServiceClient client, EditorBridgeService bridge) {
        NativePackService packs = mock(NativePackService.class);
        when(packs.isReady(anyString())).thenReturn(true);
        PptxTools tools = new PptxTools(
                client,
                mock(ProjectFileService.class),
                mock(ProjectFileRepository.class),
                bridge,
                mock(StorageServiceFactory.class),
                new AiModelProperties(),
                mock(BackgroundTaskService.class),
                chatModelFactory,
                mock(PlatformAiChannel.class),
                mock(ProjectStorageResolver.class),
                packs
        );
        ReflectionTestUtils.setField(tools, "ownAiRouting", routing);
        ReflectionTestUtils.setField(tools, "officialImagePermits", permits);
        return tools;
    }

    // --- 1. Deck tool + POST /api/agent/ppt/generate ---

    @Test
    void deckToolRefusesByDefaultAndPassesPermitIntoConfigActionWhenApproved() throws Exception {
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        PptxServiceClient client = mock(PptxServiceClient.class);
        SseEmitterService sse = mock(SseEmitterService.class);
        EditorBridgeService bridge = new EditorBridgeService(sse, JSON, null);
        bridge.setCurrentConversationId(CONV_ID);
        PptxTools tools = realPptxTools(client, bridge);
        ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "deepseek-v4-pro"));

        // Default without approval -> refuses, 0 SSE config actions, 0 official calls
        String refused = tools.pptx_generate("法律报告", PROJECT_ID, 0L, "deck", "简约", "zh", "deepseek-v4-pro");
        assertTrue(refused.startsWith("Error:"));
        verify(sse, times(0)).send(anyString(), eq("client_action"), anyString());
        verify(chatModelFactory, times(0)).ensurePaidAccess(any());

        // Approved replay (Button 1) -> emits ppt_config_required WITH officialPermit, does not log permit
        String permit = permits.issue(OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "法律报告", 0L, "deck", "简约", "zh"));
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.DECK, permit);

        String ok = tools.pptx_generate("法律报告", PROJECT_ID, 0L, "deck", "简约", "zh", "deepseek-v4-pro");
        assertFalse(ok.startsWith("Error:"));
        ArgumentCaptor<String> payloadCap = ArgumentCaptor.forClass(String.class);
        verify(sse, times(1)).send(eq(CONV_ID), eq("client_action"), payloadCap.capture());
        JsonNode actionNode = JSON.readTree(payloadCap.getValue());
        assertEquals("ppt_config_required", actionNode.path("action").asText());
        assertEquals(permit, actionNode.path("officialPermit").asText());

        // Second call without new approval -> refuses (0 extra SSE actions)
        String secondRefused = tools.pptx_generate("法律报告", PROJECT_ID, 0L, "deck", "简约", "zh", "deepseek-v4-pro");
        assertTrue(secondRefused.startsWith("Error:"));
        verify(sse, times(1)).send(eq(CONV_ID), eq("client_action"), anyString());

        // Closed config window (never POSTs) -> 0 official calls
        verify(chatModelFactory, times(0)).ensurePaidAccess(any());
        verify(client, times(0)).generatePptxWithProgress(any(), any(), any(), any(), any(), anyBoolean(), any());
        assertNoLogContains(permit);
    }

    @Test
    void deckPostHappyPathCallsOfficialExactlyOnceAndBlocksReplayExpiryMismatchAndNoBalance() {
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        AtomicBoolean sawOfficialThreadFlag = new AtomicBoolean(false);
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenAnswer(inv -> {
                    sawOfficialThreadFlag.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
                    return "PPTX 生成成功！";
                });

        // Happy path: valid permit -> official called EXACTLY ONCE, ai.own.active stays deepseek
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "年度总结", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);
        ResponseEntity<?> okResp = controller.performPptGeneration(deckReq("年度总结", permit), SESSION_ID);
        assertEquals(200, okResp.getStatusCode().value());
        assertTrue(sawOfficialThreadFlag.get(), "background execution must run with official thread authorization");
        assertEquals(List.of(true), balanceCheckedOnOfficial);
        assertEquals("deepseek", db.get(OwnAiSelection.KEY_ACTIVE), "permit must not alter ai.own.active");
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // Replay same permit -> 409 official_permit_invalid, 0 additional official calls
        ResponseEntity<?> replayResp = controller.performPptGeneration(deckReq("年度总结", permit), SESSION_ID);
        assertEquals(409, replayResp.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) replayResp.getBody()).get("reason"));
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // Missing permit -> 409, 0 additional official calls
        ResponseEntity<?> missingResp = controller.performPptGeneration(deckReq("年度总结", null), SESSION_ID);
        assertEquals(409, missingResp.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) missingResp.getBody()).get("reason"));

        // Changed topic -> 409, 0 additional official calls
        String pTopic = permits.issue(scope);
        ResponseEntity<?> topicResp = controller.performPptGeneration(deckReq("另一个主题", pTopic), SESSION_ID);
        assertEquals(409, topicResp.getStatusCode().value());

        // Switched account (deepseek -> claude) -> 409, 0 additional official calls
        String pSwitch = permits.issue(scope);
        db.put(OwnAiSelection.KEY_ACTIVE, "claude");
        ResponseEntity<?> switchResp = controller.performPptGeneration(deckReq("年度总结", pSwitch), SESSION_ID);
        assertEquals(409, switchResp.getStatusCode().value());
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");

        // Switched conversation -> 409, 0 additional official calls
        String pConv = permits.issue(scope);
        AiAgentController.PptGenerationRequest otherConvReq = deckReq("年度总结", pConv);
        otherConvReq.setConversationId("conv-other");
        ResponseEntity<?> convResp = controller.performPptGeneration(otherConvReq, SESSION_ID);
        assertEquals(409, convResp.getStatusCode().value());

        // Expired permit (30 min) -> 409, 0 additional official calls
        String pExp = permits.issue(scope);
        clock.advance(Duration.ofMinutes(31));
        ResponseEntity<?> expResp = controller.performPptGeneration(deckReq("年度总结", pExp), SESSION_ID);
        assertEquals(409, expResp.getStatusCode().value());

        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // No balance -> ensurePaidAccess throws AccountException, pptxTools STILL called 0 additional times, permit burned
        String pNoBal = permits.issue(scope);
        doThrow(new AccountException(AccountException.Kind.CONFLICT, "余额不足", "insufficient_credits"))
                .when(chatModelFactory).ensurePaidAccess(USER_ID);
        assertThrows(AccountException.class,
                () -> controller.performPptGeneration(deckReq("年度总结", pNoBal), SESSION_ID));
        verify(chatModelFactory, times(2)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        // Permit was consumed before ensurePaidAccess -> retrying same permit returns 409 without calling ensurePaidAccess again
        ResponseEntity<?> afterNoBal = controller.performPptGeneration(deckReq("年度总结", pNoBal), SESSION_ID);
        assertEquals(409, afterNoBal.getStatusCode().value());
        verify(chatModelFactory, times(2)).ensurePaidAccess(USER_ID);

        assertNoLogContains(permit, pTopic, pSwitch, pConv, pExp, pNoBal, scope.contentDigest());
    }

    @Test
    void openRouterAndOfficialNeedNoPermitForDeck() {
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX 生成成功！");

        // Official AI -> 200 without permit
        db.remove(OwnAiSelection.KEY_ACTIVE);
        assertEquals(200, controller.performPptGeneration(deckReq("主题", null), SESSION_ID).getStatusCode().value());
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // OpenRouter (hasImageModel == true) -> 200 without permit
        db.put(OwnAiSelection.KEY_ACTIVE, "openrouter");
        assertEquals(200, controller.performPptGeneration(deckReq("主题", null), SESSION_ID).getStatusCode().value());
        verify(pptxToolsMock, times(2)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    // --- 2. POST /api/agent/ppt/retry-missing ---

    @Test
    void retryMissingIssuesPermitOnFirstPostThenConsumesOnceAndBlocksReplayMismatchAndNoBalance() {
        db.put(OwnAiSelection.KEY_ACTIVE, "openai");
        AtomicBoolean sawOfficialFlag = new AtomicBoolean(false);
        when(missingPagesMock.retry(eq(PROJECT_ID), eq(555L), eq(CONV_ID), eq(USER_ID), eq(false), eq("zh")))
                .thenAnswer(inv -> {
                    sawOfficialFlag.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
                    return "PPTX 生成成功！";
                });

        var starter = mock(com.checkba.service.pack.LocalServiceStarter.class);
        ReflectionTestUtils.setField(controller, "starter", starter);
        // First POST without permit -> 409 official_image_required + officialPermit + provider, 0 official calls
        ResponseEntity<?> first = controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID);
        assertEquals(409, first.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body1 = (Map<String, Object>) first.getBody();
        assertEquals("official_image_required", body1.get("reason"));
        assertEquals("openai", body1.get("provider"));
        String issuedPermit = (String) body1.get("officialPermit");
        assertNotNull(issuedPermit);
        assertFalse(String.valueOf(body1.get("message")).contains("没有图片模型"));
        verify(chatModelFactory, times(0)).ensurePaidAccess(any());
        verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());

        // Second POST with returned permit -> 200 OK, official called EXACTLY ONCE
        ResponseEntity<?> second = controller.retryMissingPptPages(retryReq(555L, issuedPermit), SESSION_ID);
        assertEquals(200, second.getStatusCode().value());
        assertTrue(sawOfficialFlag.get());
        assertEquals(List.of(true), balanceCheckedOnOfficial);
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(missingPagesMock, times(1)).retry(eq(PROJECT_ID), eq(555L), eq(CONV_ID), eq(USER_ID), eq(false), eq("zh"));
        verify(starter, times(1)).userAsked("pptx-service", "mineru-service");

        // Replay same permit -> 409 official_permit_invalid, 0 additional official calls
        ResponseEntity<?> replay = controller.retryMissingPptPages(retryReq(555L, issuedPermit), SESSION_ID);
        assertEquals(409, replay.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) replay.getBody()).get("reason"));
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(missingPagesMock, times(1)).retry(any(), any(), any(), any(), anyBoolean(), any());

        // Issue another permit, then switch account -> 409, 0 additional official calls
        String p2 = (String) ((Map<?, ?>) controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID).getBody())
                .get("officialPermit");
        db.put(OwnAiSelection.KEY_ACTIVE, "claude");
        ResponseEntity<?> switched = controller.retryMissingPptPages(retryReq(555L, p2), SESSION_ID);
        assertEquals(409, switched.getStatusCode().value());
        db.put(OwnAiSelection.KEY_ACTIVE, "openai");
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(missingPagesMock, times(1)).retry(any(), any(), any(), any(), anyBoolean(), any());

        // No balance on valid retry permit -> AccountException, missingPagesMock NOT called
        String p3 = (String) ((Map<?, ?>) controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID).getBody())
                .get("officialPermit");
        doThrow(new AccountException(AccountException.Kind.CONFLICT, "余额不足", "insufficient_credits"))
                .when(chatModelFactory).ensurePaidAccess(USER_ID);
        assertThrows(AccountException.class,
                () -> controller.retryMissingPptPages(retryReq(555L, p3), SESSION_ID));
        verify(missingPagesMock, times(1)).retry(any(), any(), any(), any(), anyBoolean(), any());

        assertNoLogContains(issuedPermit, p2, p3);
    }

    // --- 3. Round-1 Review Probes (FIX-OFFICIAL-IMAGE-1.md items 1, 2, 4 + regression probes) ---

    @Test
    void switchedToOfficialMustRejectAndConsumeOldDeckPermit() {
        selection.setActive("deepseek");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);
        selection.setActive(null);

        ResponseEntity<?> first = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        ResponseEntity<?> second = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);

        assertEquals(409, first.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) first.getBody()).get("reason"));
        assertEquals(409, second.getStatusCode().value());
        verifyNoInteractions(pptxToolsMock, chatModelFactory);
        assertNoLogContains(permit, scope.contentDigest());
    }

    @Test
    void switchedToOpenRouterMustRejectOldDeckPermit() {
        selection.setActive("deepseek");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);
        selection.setActive("openrouter");

        ResponseEntity<?> first = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        ResponseEntity<?> second = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);

        assertEquals(409, first.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) first.getBody()).get("reason"));
        assertEquals(409, second.getStatusCode().value());
        verifyNoInteractions(pptxToolsMock, chatModelFactory);
        assertNoLogContains(permit, scope.contentDigest());
    }

    @Test
    void switchedToOpenRouterMustRejectOldRetryPermit() {
        selection.setActive("deepseek");
        ResponseEntity<?> initial = controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID);
        assertEquals(409, initial.getStatusCode().value());
        String permit = (String) ((Map<?, ?>) initial.getBody()).get("officialPermit");
        selection.setActive("openrouter");

        ResponseEntity<?> first = controller.retryMissingPptPages(retryReq(555L, permit), SESSION_ID);
        ResponseEntity<?> second = controller.retryMissingPptPages(retryReq(555L, permit), SESSION_ID);

        assertEquals(409, first.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) first.getBody()).get("reason"));
        assertEquals(409, second.getStatusCode().value());
        verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());
        verifyNoInteractions(chatModelFactory);
        assertNoLogContains(permit);
    }

    @Test
    void switchedToOfficialMustRejectOldRetryPermit() {
        selection.setActive("deepseek");
        ResponseEntity<?> initial = controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID);
        String permit = (String) ((Map<?, ?>) initial.getBody()).get("officialPermit");
        selection.setActive(null);

        ResponseEntity<?> first = controller.retryMissingPptPages(retryReq(555L, permit), SESSION_ID);
        assertEquals(409, first.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) first.getBody()).get("reason"));
        verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());
        verifyNoInteractions(chatModelFactory);
        assertNoLogContains(permit);
    }

    @Test
    void accountSwitchedAwayAndBackMustInvalidateDeckPermit() {
        selection.setActive("deepseek");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);
        selection.setActive("claude");
        selection.setActive("deepseek");

        ResponseEntity<?> resp = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        assertEquals(409, resp.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) resp.getBody()).get("reason"));
        verifyNoInteractions(pptxToolsMock, chatModelFactory);
        assertNoLogContains(permit, scope.contentDigest());
    }

    @Test
    void sameProviderCredentialReplacementMustInvalidatePermit() {
        selection.setActive("deepseek");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);
        String replacementKey = "synthetic-replacement-only";
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account(replacementKey, null)));

        ResponseEntity<?> resp = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        assertEquals(409, resp.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) resp.getBody()).get("reason"));
        verifyNoInteractions(pptxToolsMock, chatModelFactory);
        assertNoLogContains(permit, replacementKey, scope.contentDigest());
    }

    @Test
    void identicalAccountRedeliveryPreservesPermitWhileRemovalInvalidatesIt() {
        selection.setActive("deepseek");
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX 生成成功！");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);

        // Desktop re-delivers identical account map -> permit MUST stay valid
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        ));
        ResponseEntity<?> ok = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        assertEquals(200, ok.getStatusCode().value());
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // Removing provider -> permit MUST be invalidated (0 extra calls)
        String permitBeforeRemove = permits.issue(scope);
        accounts.replaceAll(Map.of(
                "claude", new OwnAiAccounts.Account("sk-ant", null)
        ));
        ResponseEntity<?> rejected = controller.performPptGeneration(deckReq("synthetic topic", permitBeforeRemove), SESSION_ID);
        assertEquals(409, rejected.getStatusCode().value());
        assertEquals("official_permit_invalid", ((Map<?, ?>) rejected.getBody()).get("reason"));
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        assertNoLogContains(permit, permitBeforeRemove, "sk-ds", "sk-ant");
    }

    @Test
    void revokeForConversationInvalidatesOnlyTargetConversationPermits() {
        selection.setActive("deepseek");
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX 生成成功！");

        OfficialImagePermits.Scope conv1Scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        OfficialImagePermits.Scope conv2Scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, "conv-other", "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String deckConv1 = permits.issue(conv1Scope);
        String retryConv1 = (String) ((Map<?, ?>) controller.retryMissingPptPages(retryReq(555L, null), SESSION_ID).getBody())
                .get("officialPermit");
        String deckConv2 = permits.issue(conv2Scope);

        assertEquals(2, permits.revokeForConversation(USER_ID, CONV_ID));

        assertEquals(409, controller.performPptGeneration(deckReq("synthetic topic", deckConv1), SESSION_ID).getStatusCode().value());
        assertEquals(409, controller.retryMissingPptPages(retryReq(555L, retryConv1), SESSION_ID).getStatusCode().value());
        verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());
        verify(chatModelFactory, times(0)).ensurePaidAccess(any());

        // Other conversation permit remains valid and runs exactly once
        AiAgentController.PptGenerationRequest otherReq = deckReq("synthetic topic", deckConv2);
        otherReq.setConversationId("conv-other");
        assertEquals(200, controller.performPptGeneration(otherReq, SESSION_ID).getStatusCode().value());
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        assertNoLogContains(deckConv1, retryConv1, deckConv2);
    }

    /** The run that handed the permit over is already finished; pressing stop must still end it, for this user only. */
    @Test
    void stopWithNoActiveRunEndsThePermit() {
        selection.setActive("deepseek");
        String permit = permits.issue(OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh"));

        assertEquals(403, controller.cancelGeneration("conv-of-someone-else", SESSION_ID).getStatusCode().value());
        assertEquals(200, controller.cancelGeneration(CONV_ID, SESSION_ID).getStatusCode().value());

        assertEquals(409, controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID).getStatusCode().value());
        verify(chatModelFactory, never()).ensurePaidAccess(any());
    }

    @Test
    void rootFolderNormalizationMustNotBreakApprovedDeck() {
        selection.setActive("deepseek");
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX 生成成功！");
        ProjectFileService files = mock(ProjectFileService.class);

        // 1. parentId: 0 normalized via normalizeDeckArgs + issueDeckPermit matches resolved null from ToolRegistry
        OfficialImageConfirmation.DeckArgs rootArgs = OfficialImageConfirmation.normalizeDeckArgs(
                "{\"topic\":\"synthetic topic\",\"parentId\":0,\"fileName\":\"deck\",\"style\":\"简约\",\"language\":\"zh\"}",
                files, PROJECT_ID, null);
        assertNull(rootArgs.parentId());
        String permit = OfficialImageConfirmation.issueDeckPermit(
                permits, USER_ID, PROJECT_ID, CONV_ID, "deepseek", rootArgs);
        AiAgentController.PptGenerationRequest req = deckReq("synthetic topic", permit);
        // ToolRegistry applies GeneratedFileLocation.resolve before invoking pptx_generate (0L -> null).
        req.setParentId(GeneratedFileLocation.resolve(files, PROJECT_ID, 0L, null));

        ResponseEntity<?> resp = controller.performPptGeneration(req, SESSION_ID);
        assertEquals(200, resp.getStatusCode().value());
        verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // 2. Omitted parentId binds the frozen default folder (77L) and alias "name" binds fileName;
        //    non-root folder 77L MUST NOT match null or 0L or another folder 88L.
        com.checkba.model.entity.ProjectFile folder77 = new com.checkba.model.entity.ProjectFile();
        folder77.setId(77L);
        folder77.setProjectId(PROJECT_ID);
        folder77.setIsFolder(true);
        folder77.setIsDeleted(false);
        folder77.setName("reports");
        when(files.findFile(77L)).thenReturn(Optional.of(folder77));

        OfficialImageConfirmation.DeckArgs defaultFolderArgs = OfficialImageConfirmation.normalizeDeckArgs(
                "{\"topic\":\"synthetic topic\",\"name\":\"aliased-deck\",\"style\":\"简约\",\"language\":\"zh\"}",
                files, PROJECT_ID, 77L);
        assertEquals(77L, defaultFolderArgs.parentId());
        assertEquals("aliased-deck", defaultFolderArgs.fileName());

        // Mismatched null / 0L / 88L against 77L -> 409, 0 extra calls
        for (Long badParent : new Long[]{null, 0L, 88L}) {
            String pBad = OfficialImageConfirmation.issueDeckPermit(
                    permits, USER_ID, PROJECT_ID, CONV_ID, "deepseek", defaultFolderArgs);
            AiAgentController.PptGenerationRequest badReq = deckReq("synthetic topic", pBad);
            badReq.setParentId(badParent);
            badReq.setFileName("aliased-deck");
            assertEquals(409, controller.performPptGeneration(badReq, SESSION_ID).getStatusCode().value());
        }
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        // Exact 77L + aliased fileName -> 200, 1 extra call
        String pGood = OfficialImageConfirmation.issueDeckPermit(
                permits, USER_ID, PROJECT_ID, CONV_ID, "deepseek", defaultFolderArgs);
        AiAgentController.PptGenerationRequest goodReq = deckReq("synthetic topic", pGood);
        goodReq.setParentId(77L);
        goodReq.setFileName("aliased-deck");
        assertEquals(200, controller.performPptGeneration(goodReq, SESSION_ID).getStatusCode().value());
        verify(pptxToolsMock, times(2)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        assertNoLogContains(permit, pGood);
    }

    @Test
    void failureAfterConsumeRequiresFreshApproval() {
        selection.setActive("deepseek");
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("synthetic task failure"));
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);

        assertEquals(200, controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID).getStatusCode().value());
        assertEquals(409, controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID).getStatusCode().value());
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void scopeEditsFollowContractAndExportEditableDoesNotInvalidate() {
        selection.setActive("deepseek");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        for (String field : List.of("topic", "style", "language", "fileName")) {
            AiAgentController.PptGenerationRequest r = deckReq("synthetic topic", permits.issue(scope));
            switch (field) {
                case "topic" -> r.setTopic("other topic");
                case "style" -> r.setStyle("other style");
                case "language" -> r.setLanguage("en");
                case "fileName" -> r.setFileName(" deck ");
            }
            assertEquals(409, controller.performPptGeneration(r, SESSION_ID).getStatusCode().value(), field);
        }
        verify(pptxToolsMock, times(0)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

        AiAgentController.PptGenerationRequest editableReq = deckReq("synthetic topic", permits.issue(scope));
        editableReq.setExportEditable(true);
        assertEquals(200, controller.performPptGeneration(editableReq, SESSION_ID).getStatusCode().value());
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    // --- 4. Round-2 Review Probes (FIX-OFFICIAL-IMAGE-2.md) ---

    @Test
    void editingUnselectedAccountMustKeepCurrentPermit() {
        selection.setActive("deepseek");
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX 生成成功！");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = permits.issue(scope);

        // Only edit Claude's key while DeepSeek is active; DeepSeek's key/URL and active provider are unchanged.
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "claude", new OwnAiAccounts.Account("synthetic-other-account-only", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        ));

        ResponseEntity<?> resp = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID);
        assertEquals(200, resp.getStatusCode().value(), "editing another unselected provider must not revoke active permit");
        verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        assertNoLogContains(permit, "synthetic-other-account-only");
    }

    @Test
    void publishedCredentialChangeMustRejectBeforeRevocationListenerFinishes() throws Exception {
        selection.setActive("deepseek");
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean pause = new AtomicBoolean(false);
        // Pause on the POST-PUBLISH revocation callback (new credentials are already visible via find()),
        // verifying the pre-publish revocation already invalidated the old permit before new state became visible.
        OwnAiAccounts customAccounts = new OwnAiAccounts() {
            @Override
            public void addProviderChangeListener(java.util.function.Consumer<String> listener) {
                super.addProviderChangeListener(provider -> {
                    if (pause.get()
                            && "deepseek".equals(provider)
                            && find("deepseek").map(Account::apiKey).map("synthetic-new-active-account"::equals).orElse(false)) {
                        published.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) {
                                throw new AssertionError("release timeout");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    listener.accept(provider);
                });
            }
        };
        customAccounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        ));
        ReflectionTestUtils.setField(selection, "accounts", customAccounts);
        ReflectionTestUtils.setField(routing, "accounts", customAccounts);
        OfficialImagePermits wiredPermits = new OfficialImagePermits(clock, customAccounts, selection);
        ReflectionTestUtils.setField(controller, "officialImagePermits", wiredPermits);

        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String permit = wiredPermits.issue(scope);
        pause.set(true);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<?> updating = exec.submit(() -> customAccounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("synthetic-new-active-account", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        )));
        int status;
        try {
            assertTrue(published.await(3, TimeUnit.SECONDS));
            assertEquals("synthetic-new-active-account", customAccounts.find("deepseek").orElseThrow().apiKey());
            status = controller.performPptGeneration(deckReq("synthetic topic", permit), SESSION_ID).getStatusCode().value();
        } finally {
            release.countDown();
            updating.get(4, TimeUnit.SECONDS);
            exec.shutdownNow();
        }
        assertEquals(409, status, "old approval must be rejected once active credential change is published");
        verify(pptxToolsMock, times(0)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void providerSwitchPublishedBetweenScopeCaptureAndConsumeMustReject() throws Exception {
        SystemSettingService concurrentSettings = mock(SystemSettingService.class);
        Map<String, String> concurrentDb = new ConcurrentHashMap<>();
        when(concurrentSettings.get(anyString(), any()))
                .thenAnswer(i -> concurrentDb.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { concurrentDb.put(i.getArgument(0), i.getArgument(1)); return null; })
                .when(concurrentSettings).set(anyString(), anyString());

        CountDownLatch enteredConsume = new CountDownLatch(1);
        CountDownLatch allowConsume = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch allowRevoke = new CountDownLatch(1);

        // Pause on the POST-PUBLISH active-change callback (when activeProviderId() is already "claude"),
        // verifying the pre-publish revocation already invalidated the old DeepSeek permit before "claude" became visible.
        OwnAiSelection concurrentSel = new OwnAiSelection(accounts, concurrentSettings, true) {
            @Override
            public void addActiveChangeListener(Runnable r) {
                super.addActiveChangeListener(() -> {
                    if ("claude".equals(rawActive())) {
                        changed.countDown();
                        try {
                            if (!allowRevoke.await(5, TimeUnit.SECONDS)) {
                                throw new AssertionError("revoke timeout");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                    }
                    r.run();
                });
            }
        };
        concurrentSel.setActive("deepseek");
        OwnAiRouting concurrentRouting = new OwnAiRouting(accounts, concurrentSel);
        OfficialImagePermits gatedPermits = new OfficialImagePermits(clock, accounts, concurrentSel) {
            @Override
            public boolean consume(String id, Scope expected) {
                enteredConsume.countDown();
                try {
                    if (!allowConsume.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("consume timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return super.consume(id, expected);
            }
        };
        ReflectionTestUtils.setField(controller, "ownAiRouting", concurrentRouting);
        ReflectionTestUtils.setField(controller, "officialImagePermits", gatedPermits);

        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                USER_ID, PROJECT_ID, CONV_ID, "deepseek", "synthetic topic", 0L, "deck", "简约", "zh");
        String token = gatedPermits.issue(scope);
        AiAgentController.PptGenerationRequest req = deckReq("synthetic topic", token);

        ExecutorService threads = Executors.newFixedThreadPool(2);
        Future<ResponseEntity<?>> response = threads.submit(() -> controller.performPptGeneration(req, SESSION_ID));
        Future<?> switching = null;
        int status;
        try {
            assertTrue(enteredConsume.await(3, TimeUnit.SECONDS));
            switching = threads.submit(() -> concurrentSel.setActive("claude"));
            assertTrue(changed.await(3, TimeUnit.SECONDS));
            assertEquals("claude", concurrentRouting.activeProviderId());
            allowConsume.countDown();
            status = response.get(3, TimeUnit.SECONDS).getStatusCode().value();
        } finally {
            allowConsume.countDown();
            allowRevoke.countDown();
            if (switching != null) switching.get(3, TimeUnit.SECONDS);
            threads.shutdownNow();
        }
        assertEquals(409, status);
        verify(pptxToolsMock, times(0)).performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void sendPptConfigActionIncludesClientRequestIdWhenAvailableAndOmitsWhenUnavailable() throws Exception {
        SseEmitterService sse = mock(SseEmitterService.class);
        AgentInboxService inbox = mock(AgentInboxService.class);
        when(inbox.activeClientRequestId("run-turn-42")).thenReturn("client-req-42");
        when(inbox.activeClientRequestId("run-no-client-req")).thenReturn(null);

        EditorBridgeService bridge = new EditorBridgeService(sse, JSON, null);
        ReflectionTestUtils.setField(bridge, "agentInboxService", inbox);
        bridge.setCurrentConversationId(CONV_ID);

        // 1. With matching ToolContext runId + active clientRequestId -> included in ppt_config_required
        ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "deepseek-v4-pro",
                List.of(), null, "run-turn-42", null));
        bridge.sendPptConfigAction(Map.of("topic", "Q4", "projectId", PROJECT_ID), "permit-synthetic-1");

        // 2. When activeClientRequestId returns null -> clientRequestId key MUST be omitted
        ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "deepseek-v4-pro",
                List.of(), null, "run-no-client-req", null));
        bridge.sendPptConfigAction(Map.of("topic", "Q4", "projectId", PROJECT_ID), "permit-synthetic-2");

        // 3. When ToolContext has no runId -> clientRequestId key MUST be omitted
        ToolContextHolder.clear();
        bridge.sendPptConfigAction(Map.of("topic", "Q4", "projectId", PROJECT_ID), null);

        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(sse, times(3)).send(eq(CONV_ID), eq("client_action"), payloads.capture());

        JsonNode first = JSON.readTree(payloads.getAllValues().get(0));
        assertEquals("ppt_config_required", first.path("action").asText());
        assertEquals("client-req-42", first.path("clientRequestId").asText());
        assertEquals("permit-synthetic-1", first.path("officialPermit").asText());

        JsonNode second = JSON.readTree(payloads.getAllValues().get(1));
        assertEquals("ppt_config_required", second.path("action").asText());
        assertFalse(second.has("clientRequestId"), "unavailable clientRequestId must be omitted");

        JsonNode third = JSON.readTree(payloads.getAllValues().get(2));
        assertEquals("ppt_config_required", third.path("action").asText());
        assertFalse(third.has("clientRequestId"), "missing ToolContext must omit clientRequestId");
        assertNoLogContains("permit-synthetic-1", "permit-synthetic-2");
    }

    private void assertNoLogContains(String... secrets) {
        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            String msg = ev.getFormattedMessage();
            for (String s : secrets) {
                if (s != null && !s.isBlank()) {
                    assertFalse(msg.contains(s), "Secret permit/digest leaked into log: " + ev.getLoggerName());
                }
            }
        }
    }
}
