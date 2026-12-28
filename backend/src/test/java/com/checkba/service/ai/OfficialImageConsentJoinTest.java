// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.tools.ImageAssetTools;
import com.checkba.service.ai.tools.PptxTools;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * From the reviewer of the join (dev-board#2863): real orchestrator, permit, image tool, model factory and consent
 * record; only the user's own model, the repositories and the outside services are stand-ins.
 *
 * <p>The user has an account of their own, never agreed to material leaving the mainland, and presses "official AI,
 * this once". The consent has to be asked in the form the two apps already show as a card, before any permit exists.
 * The reviewer's version also expected the image tool to have been reached and to answer with a sentence about the
 * consent; that was the fault itself, so here the tool must not run at all until the user agrees.
 */
class OfficialImageConsentJoinTest {

    private static final String CONV = "join-image";
    private static final String IMAGE = "image_generate_asset";
    private static final String ARGS =
            "{\"requestKey\":\"join-one\",\"prompt\":\"synthetic blue square\",\"aspectRatio\":\"1:1\"}";

    private final AgentOrchestratorOfficialImageTest h = new AgentOrchestratorOfficialImageTest();
    private final Map<String, String> stored = new HashMap<>(Map.of("ai.activeProvider", "AWD_CLOUD"));
    private final PlatformAiChannel platform = mock(PlatformAiChannel.class);
    private final PlatformCreditsGate credits = mock(PlatformCreditsGate.class);
    private final PlatformUsageAccountant usage = mock(PlatformUsageAccountant.class);
    private final PptxServiceClient client = mock(PptxServiceClient.class);
    private ChatModelFactory factory;
    private CrossBorderConsentService consent;
    private SseEmitterService sse;
    private String card;
    private Instant now = Instant.parse("2026-12-27T00:00:00Z");

    @BeforeEach
    void setUp() throws Exception {
        h.setUp();
        OfficialImagePermits permits = new OfficialImagePermits(new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        }, h.account.accounts, h.account.selection);
        h.orchestrator.setOfficialImageForTest(h.account.routing, permits);

        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        doAnswer(i -> { stored.putAll(i.getArgument(0)); return null; }).when(settings).setMany(any());
        String base = "http://127.0.0.1:9/api/account/ai/v1";
        when(platform.usesMachineKey(any())).thenReturn(true);
        when(platform.availableFor(any())).thenReturn(true);
        when(platform.isBailian()).thenReturn(true);
        when(platform.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_synthetic", "fp", null, "bailian", base, "stay-max"));
        when(platform.apiKey()).thenReturn("awdai_synthetic");
        when(platform.baseUrl(anyString())).thenReturn(base);
        AccountTransport transport = mock(AccountTransport.class);
        when(transport.send(any(), any(), any(), any())).thenReturn(new AccountTransport.Reply(200, """
                {"defaultModel":"stay-max","currency":"CNY","marginMultiplier":1,"models":[
                {"id":"stay-max","name":"Stay Max","contextLength":100000,"maxOutputTokens":8000,"supportsTools":true,
                "supportsVision":true,"inputPricePerMillion":1,"outputPricePerMillion":2}]}"""));
        factory = new ChatModelFactory(new AiModelProperties(), settings, platform, credits, usage,
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        factory.setOwnAiRoutingForTest(h.account.routing);
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("synthetic-account");
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        consent = new CrossBorderConsentService(settings, account, site);
        ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
        ReflectionTestUtils.setField(factory, "platformModelCatalog",
                new PlatformModelCatalog(platform, transport, "https://openrouter.ai/api/v1"));
        // The orchestrator's own factory is a stand-in for the model; its consent question is the real one
        doAnswer(i -> { factory.requireImageConsent(i.getArgument(0)); return null; })
                .when(h.chatModelFactory).requireImageConsent(any());

        when(client.isHealthy()).thenReturn(true);
        when(client.createProject(any())).thenReturn("svc-image");
        when(client.startAsset(any(), any(), any(), any())).thenReturn("task-image");
        EditorBridgeService editor = mock(EditorBridgeService.class);
        when(editor.getCurrentConversationId()).thenReturn(CONV);
        PptxTools ppt = new PptxTools(client, h.projectFiles, mock(ProjectFileRepository.class), editor,
                mock(StorageServiceFactory.class), new AiModelProperties(), mock(BackgroundTaskService.class), factory,
                platform, mock(ProjectStorageResolver.class), mock(NativePackService.class));
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(1L, 7L)).thenReturn(true);
        ImageAssetTools image = new ImageAssetTools(h.imageTasks, members, h.projectFiles, client, ppt,
                mock(ProjectStorageResolver.class), editor, mock(PlatformTransactionManager.class),
                mock(CloudStorageQuotaService.class));
        for (Object tool : new Object[]{ppt, image}) {
            ReflectionTestUtils.setField(tool, "ownAiRouting", h.account.routing);
            ReflectionTestUtils.setField(tool, "officialImagePermits", permits);
        }
        ToolRegistry registry = new ToolRegistry(List.of(image), new PluginService(), new ClientCapabilityService());
        sse = (SseEmitterService) ReflectionTestUtils.getField(h.orchestrator, "sseEmitterService");
        ReflectionTestUtils.setField(registry, "sseEmitterService", sse);
        ReflectionTestUtils.setField(registry, "projectFileService", h.projectFiles);
        registry.init();
        doAnswer(i -> registry.execute(i.getArgument(0), i.getArgument(1), i.getArgument(2)))
                .when(h.toolRegistry).execute(eq(IMAGE), any(), any());

        assertTrue(consent.isRequired());
        assertTrue(factory.usesOwnAccount());
        h.ask(CONV, IMAGE, ARGS);
        card = h.onlyCard();
    }

    @AfterEach
    void tearDown() {
        OfficialImageConfirmation.withdrawReplay(CONV);
    }

    private AgentOrchestratorOfficialImageTest.ScriptModel useOfficialOnce() {
        return h.press(CONV, card, OfficialImageConfirmation.USE_OFFICIAL_ZH);
    }

    private List<String> events() {
        return mockingDetails(sse).getInvocations().stream().filter(i -> i.getMethod().getName().equals("send"))
                .filter(i -> i.getArguments().length >= 3)
                .map(i -> String.valueOf((Object) i.getArgument(1)) + ":" + String.valueOf((Object) i.getArgument(2))).toList();
    }

    private long consentAsked() {
        return events().stream().filter(e -> e.startsWith("error:") && e.contains(CrossBorderConsentService.REASON)).count();
    }

    private void nothingWentToThePlatform() {
        verify(client, never()).createProject(any());
        verify(client, never()).startAsset(any(), any(), any(), any());
        verify(h.imageTasks, never()).saveAndFlush(any());
        verify(platform, never()).apiKey();
        verifyNoInteractions(credits, usage);
        assertTrue(factory.usesOwnAccount(), "the user's own account stays the one in use");
        assertFalse(OfficialImagePermits.isOfficialAuthorizedOnThread());
        assertNull(OfficialImageConfirmation.takeApprovedPermit(CONV, OfficialImagePermits.Action.IMAGE), "no permit is waiting");
    }

    @Test
    void theConsentIsAskedAsACardBeforeAnythingRuns() {
        useOfficialOnce();
        nothingWentToThePlatform();
        verify(h.toolRegistry, never()).execute(eq(IMAGE), any(), any());
        assertEquals(1, consentAsked(), events().toString());
    }

    @Test
    void afterAgreeingTheSameCallGoesOnExactlyOnce() {
        useOfficialOnce();
        assertEquals(1, consentAsked(), events().toString());
        consent.record();
        now = now.plus(Duration.ofSeconds(30));
        useOfficialOnce();   // both apps send the same answer again after "agree"
        verify(client).startAsset(eq("svc-image"), eq("synthetic blue square"), eq("1:1"), any());
        useOfficialOnce();
        verify(client, times(1)).startAsset(any(), any(), any(), any());
        verify(h.toolRegistry, times(1)).execute(eq(IMAGE), any(), any());
        assertTrue(factory.usesOwnAccount());
    }

    @Test
    void agreeingTooLateRunsNothingAndSaysSo() {
        useOfficialOnce();
        now = now.plus(Duration.ofMinutes(20));
        useOfficialOnce();   // pressing again must not start the wait over
        now = now.plus(Duration.ofMinutes(11));
        consent.record();
        AgentOrchestratorOfficialImageTest.ScriptModel late = useOfficialOnce();
        nothingWentToThePlatform();
        assertEquals(0, late.calls.get(), "the sentence comes from us, not from a model");
        assertTrue(events().stream().anyMatch(e -> e.contains("等待同意的时间过了")), events().toString());
    }

    @Test
    void anotherAnswerInsteadOfTheConsentEndsTheCall() {
        useOfficialOnce();
        AgentOrchestratorOfficialImageTest.ScriptModel refused = h.press(CONV, card, "算了");
        assertTrue(refused.seen().contains(OfficialImageConfirmation.cancelledNote()), refused.seen());
        consent.record();
        useOfficialOnce();
        nothingWentToThePlatform();
        verify(h.toolRegistry, never()).execute(eq(IMAGE), any(), any());
    }
}
