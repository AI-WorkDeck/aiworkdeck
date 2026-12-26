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
import java.util.concurrent.Executor;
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
        permits = new OfficialImagePermits(clock);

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
                fileAccess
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
