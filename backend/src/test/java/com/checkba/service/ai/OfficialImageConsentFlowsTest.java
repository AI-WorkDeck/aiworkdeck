// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.controller.AuthController;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.repository.ImageAssetGenerationRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserSessionService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountTransport;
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
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The user works on an account of their own, has never agreed to material leaving the mainland, and picks the official
 * image "just this once" (dev-board#2863). Every way in must ask first. Until they agree nothing is generated and the
 * platform has checked no balance, recorded no use and handed out no key. The question itself does not use up the
 * permit: after "agree" the same permit works once, and never a second time. The gate, the model catalogue,
 * the permits and the consent record are the real ones; only the platform and the picture service are stand-ins.
 *
 * <p>{@code mainlandList=true} is the case that used to slip through: with a mainland text model to fall back on, the
 * paid-access check lets the turn go ahead, but the picture model has nothing to fall back on.
 */
class OfficialImageConsentFlowsTest {

    private static final Long USER = 42L;
    private static final Long PROJECT = 100L;
    private static final Long FILE = 555L;
    private static final String CONV = "conv-image-consent";
    private static final String SESSION = "sess-image-consent";

    private final Map<String, String> stored = new HashMap<>(Map.of(
            "ai.activeProvider", "AWD_CLOUD", OwnAiSelection.KEY_ACTIVE, "deepseek"));
    private final PlatformAiChannel channel = mock(PlatformAiChannel.class);
    private final PlatformCreditsGate credits = mock(PlatformCreditsGate.class);
    private final PlatformUsageAccountant accountant = mock(PlatformUsageAccountant.class);
    private final PptxServiceClient client = mock(PptxServiceClient.class);
    private final PptxTools deckTools = mock(PptxTools.class);
    private final PptxMissingPagesService missingPages = mock(PptxMissingPagesService.class);
    private final ImageAssetGenerationRepository assets = mock(ImageAssetGenerationRepository.class);

    private String mainland = "";
    private OwnAiRouting routing;
    private OfficialImagePermits permits;
    private CrossBorderConsentService consent;
    private AiAgentController controller;
    private ImageAssetTools imageTools;
    private Object previousSessions;
    private Object previousIdentity;

    @BeforeEach
    void setUp() throws Exception {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> stored.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> stored.put(inv.getArgument(0), inv.getArgument(1))).when(settings).set(anyString(), anyString());
        doAnswer(inv -> { stored.putAll(inv.getArgument(0)); return null; }).when(settings).setMany(any());

        OwnAiAccounts accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("fake-deepseek", null)));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        routing = new OwnAiRouting(accounts, selection);
        permits = new OfficialImagePermits(Clock.systemUTC(), accounts, selection);

        String base = "http://127.0.0.1:9/api/account/ai/v1";
        when(channel.isBailian()).thenReturn(true);
        when(channel.usesMachineKey(any())).thenReturn(true);
        when(channel.availableFor(any())).thenReturn(true);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_synthetic", "fp", null, "bailian", base, "stay-max"));
        when(channel.apiKey()).thenReturn("awdai_synthetic");
        when(channel.baseUrl(anyString())).thenReturn(base);
        AccountTransport transport = mock(AccountTransport.class);
        when(transport.send(any(), any(), any(), any())).thenAnswer(inv -> new AccountTransport.Reply(200, """
                {"defaultModel":"stay-max","currency":"CNY","marginMultiplier":1,"models":[
                {"id":"stay-max","name":"Stay Max","contextLength":100000,"maxOutputTokens":8000,"supportsTools":true,
                "supportsVision":true,"inputPricePerMillion":1,"outputPricePerMillion":2}]%s}""".formatted(mainland)));
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("acct-1");
        consent = new CrossBorderConsentService(settings, account, site);
        ChatModelFactory factory = new ChatModelFactory(new AiModelProperties(), settings, channel, credits, accountant,
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
        ReflectionTestUtils.setField(factory, "platformModelCatalog",
                new PlatformModelCatalog(channel, transport, "https://openrouter.ai/api/v1"));
        factory.setOwnAiRoutingForTest(routing);

        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(PROJECT, USER)).thenReturn(true);
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        when(messages.canUseConversation(CONV, USER)).thenReturn(true);
        when(missingPages.serviceProjectOf(PROJECT, FILE)).thenReturn("svc-proj");
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.resolveUserId(SESSION)).thenReturn(USER);
        previousSessions = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        previousIdentity = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        controller = new AiAgentController(mock(SseEmitterService.class), mock(AgentOrchestrator.class), messages,
                mock(BackgroundTaskService.class), deckTools, mock(TodoListService.class), mock(AgentRunStateService.class),
                members, mock(ClientCapabilityService.class), mock(SubAgentService.class), mock(AgentInboxService.class),
                factory, mock(ProjectFileAccessService.class), mock(ChatTurnGuard.class));
        ReflectionTestUtils.setField(controller, "pptxMissingPagesService", missingPages);
        ReflectionTestUtils.setField(controller, "taskExecutor", (Executor) Runnable::run);
        ReflectionTestUtils.setField(controller, "ownAiRouting", routing);
        ReflectionTestUtils.setField(controller, "officialImagePermits", permits);

        EditorBridgeService bridge = mock(EditorBridgeService.class);
        when(bridge.getCurrentConversationId()).thenReturn(CONV);
        when(client.isHealthy()).thenReturn(true);
        when(client.createProject(any())).thenReturn("svc-image");
        when(client.startAsset(any(), any(), any(), any())).thenReturn("task-image");
        when(assets.findByUserIdAndProjectIdAndRequestKey(any(), any(), any())).thenReturn(Optional.empty());
        ProjectFileService files = mock(ProjectFileService.class);
        PptxTools realTools = new PptxTools(client, files, mock(ProjectFileRepository.class), bridge,
                mock(StorageServiceFactory.class), new AiModelProperties(), mock(BackgroundTaskService.class), factory,
                channel, mock(ProjectStorageResolver.class), mock(NativePackService.class));
        imageTools = new ImageAssetTools(assets, members, files, client, realTools, mock(ProjectStorageResolver.class),
                bridge, mock(PlatformTransactionManager.class), mock(CloudStorageQuotaService.class));
        for (Object tool : new Object[]{realTools, imageTools}) {
            ReflectionTestUtils.setField(tool, "ownAiRouting", routing);
            ReflectionTestUtils.setField(tool, "officialImagePermits", permits);
        }
        ProjectContextHolder.setProjectId(PROJECT.toString());
        ProjectContextHolder.setUserId(USER);
        ToolContextHolder.set(new ToolContext(PROJECT, CONV, USER, "deepseek-v4-pro"));
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
        OfficialImageConfirmation.withdrawReplay(CONV);
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", previousSessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", previousIdentity);
    }

    private void mainlandList(boolean given) {
        mainland = given ? ",\"mainlandModels\":[\"stay-max\"]" : "";
    }

    private ResponseEntity<?> deck(String permit) {
        AiAgentController.PptGenerationRequest r = new AiAgentController.PptGenerationRequest();
        r.setTopic("Trade secrets");
        r.setProjectId(PROJECT);
        r.setParentId(0L);
        r.setFileName("deck");
        r.setStyle("简约");
        r.setLanguage("zh");
        r.setConversationId(CONV);
        r.setOfficialPermit(permit);
        return controller.performPptGeneration(r, SESSION);
    }

    private ResponseEntity<?> retry(String permit) {
        AiAgentController.PptRetryRequest r = new AiAgentController.PptRetryRequest();
        r.setProjectId(PROJECT);
        r.setConversationId(CONV);
        r.setFileId(FILE);
        r.setLanguage("zh");
        r.setOfficialPermit(permit);
        return controller.retryMissingPptPages(r, SESSION);
    }

    private String image(String permit) {
        OfficialImageConfirmation.approveReplay(CONV, OfficialImagePermits.Action.IMAGE, permit);
        return imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null);
    }

    private String deckPermit() {
        return permits.issue(OfficialImagePermits.Scope.forDeck(USER, PROJECT, CONV, "deepseek", "Trade secrets", 0L, "deck", "简约", "zh"));
    }

    private String retryPermit() {
        return permits.issue(OfficialImagePermits.Scope.forRetry(USER, PROJECT, CONV, "deepseek", FILE, false, "zh"));
    }

    private OfficialImagePermits.Scope imageScope() {
        return OfficialImagePermits.Scope.forImage(USER, PROJECT, CONV, "deepseek", "key-1", "draw gavel", "16:9", null);
    }

    private static void asksForTheConsent(org.junit.jupiter.api.function.Executable call) {
        AccountException refused = assertThrows(AccountException.class, call);
        assertEquals(CrossBorderConsentService.REASON, refused.getReason());
    }

    private void platformKnowsNothing() {
        verifyNoInteractions(credits, accountant);
        verify(channel, never()).apiKey();
        assertEquals("deepseek", routing.activeProviderId(), "the user's own account stays the one in use");
        assertFalse(OfficialImagePermits.isOfficialAuthorizedOnThread(), "the official scope must be closed again");
    }

    private static void permitIsGone(ResponseEntity<?> again) {
        assertEquals(409, again.getStatusCode().value());
        assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID, ((Map<?, ?>) again.getBody()).get("reason"));
    }

    @ParameterizedTest(name = "mainland list: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a whole deck")
    void deckAsksFirst(boolean list) {
        mainlandList(list);
        String permit = deckPermit();
        asksForTheConsent(() -> deck(permit));
        platformKnowsNothing();
        verifyNoInteractions(deckTools);

        consent.record();
        assertEquals(200, deck(permit).getStatusCode().value(), "the same permit goes on");
        verify(credits).ensureCredits(USER);
        int made = mockingDetails(deckTools).getInvocations().size();
        assertTrue(made > 0, "agreed: the deck is made");
        permitIsGone(deck(permit));
        assertEquals(made, mockingDetails(deckTools).getInvocations().size(), "and made only once");
    }

    @ParameterizedTest(name = "mainland list: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("only the missing pages")
    void missingPagesAskFirst(boolean list) {
        mainlandList(list);
        String permit = retryPermit();
        asksForTheConsent(() -> retry(permit));
        platformKnowsNothing();
        verifyNoInteractions(deckTools);
        verify(missingPages).serviceProjectOf(PROJECT, FILE);
        verifyNoMoreInteractions(missingPages);

        consent.record();
        assertEquals(200, retry(permit).getStatusCode().value(), "the same permit goes on");
        verify(credits).ensureCredits(USER);
        permitIsGone(retry(permit));
        verify(credits).ensureCredits(USER);
    }

    @ParameterizedTest(name = "mainland list: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a single picture made by the assistant")
    void imageAsksFirst(boolean list) {
        mainlandList(list);
        String permit = permits.issue(imageScope());
        asksForTheConsent(() -> image(permit));
        platformKnowsNothing();
        verify(assets, never()).saveAndFlush(any());
        verify(client, never()).createProject(any());
        verify(client, never()).startAsset(any(), any(), any(), any());
        assertFalse(permits.consume(permit, imageScope()), "the permit is used up");
        assertNull(OfficialImageConfirmation.takeApprovedPermit(CONV, OfficialImagePermits.Action.IMAGE), "and nothing is left to replay");

        consent.record();
        image(permits.issue(imageScope()));
        verify(credits, atLeastOnce()).ensureCredits(USER);
        verify(client).startAsset(eq("svc-image"), eq("draw gavel"), eq("16:9"), any());
    }
}
