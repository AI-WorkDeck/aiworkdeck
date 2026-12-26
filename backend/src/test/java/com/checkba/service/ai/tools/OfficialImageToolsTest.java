// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ImageAssetGeneration;
import com.checkba.repository.ImageAssetGenerationRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.pack.NativePackService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tool-layer tests for {@link ImageAssetTools#image_generate_asset}, {@link PptxTools#pptx_outline},
 * and {@link PptxTools#pptx_export_editable} under own AI accounts without image generation.
 */
class OfficialImageToolsTest {

    private static final Long USER_ID = 42L;
    private static final Long PROJECT_ID = 100L;
    private static final String CONV_ID = "conv-official-tools-1";

    private MutableClock clock;
    private Map<String, String> db;
    private OwnAiRouting routing;
    private OfficialImagePermits permits;
    private ProjectMemberService memberService;
    private ChatModelFactory chatModelFactory;
    private ListAppender<ILoggingEvent> logAppender;
    private Level previousRootLevel;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        MutableClock(Instant init) { this.now = new AtomicReference<>(init); }
        void advance(Duration d) { now.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @BeforeEach
    void setUp() {
        LangText.reset();
        clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        OwnAiAccounts accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null)
        ));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        routing = new OwnAiRouting(accounts, selection);
        permits = new OfficialImagePermits(clock, accounts, selection);
        memberService = mock(ProjectMemberService.class);
        when(memberService.hasWritePermission(PROJECT_ID, USER_ID)).thenReturn(true);
        chatModelFactory = mock(ChatModelFactory.class);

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
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logAppender);
        root.setLevel(previousRootLevel);
        if (logAppender != null) logAppender.stop();
    }

    @Test
    void imageAssetToolEnforcesPermitAllowsExistingKeyAndAssertsExactOfficialCalls() throws Exception {
        db.put(OwnAiSelection.KEY_ACTIVE, "claude");
        ImageAssetGenerationRepository repo = mock(ImageAssetGenerationRepository.class);
        ProjectFileService fileService = mock(ProjectFileService.class);
        PptxServiceClient client = mock(PptxServiceClient.class);
        PptxTools pptx = mock(PptxTools.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        when(bridge.getCurrentConversationId()).thenReturn(CONV_ID);
        when(client.isHealthy()).thenReturn(true);
        when(client.createProject(anyString())).thenReturn("svc-img-1");
        when(client.startAsset(anyString(), anyString(), anyString(), any())).thenReturn("task-img-1");

        AtomicBoolean sawOfficialFlag = new AtomicBoolean(false);
        when(pptx.buildModelConfig(null)).thenAnswer(inv -> {
            sawOfficialFlag.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
            return PptxServiceClient.ModelConfig.builder().provider("openai").apiKey("k").apiBase("http://x").build();
        });

        ImageAssetTools imageTools = new ImageAssetTools(
                repo, memberService, fileService, client, pptx,
                mock(ProjectStorageResolver.class), bridge,
                mock(PlatformTransactionManager.class), mock(CloudStorageQuotaService.class));
        ReflectionTestUtils.setField(imageTools, "ownAiRouting", routing);
        ReflectionTestUtils.setField(imageTools, "officialImagePermits", permits);

        ProjectContextHolder.setProjectId(String.valueOf(PROJECT_ID));
        ProjectContextHolder.setUserId(USER_ID);
        ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "claude-opus-5-6"));

        // Existing requestKey -> returns prior receipt WITHOUT permit, 0 official calls
        ImageAssetGeneration prior = new ImageAssetGeneration();
        prior.setId("gen-existing");
        prior.setState("PENDING");
        when(repo.findByUserIdAndProjectIdAndRequestKey(USER_ID, PROJECT_ID, "key-old"))
                .thenReturn(Optional.of(prior));
        String existing = imageTools.image_generate_asset("key-old", "draw court", "16:9", null);
        assertTrue(existing.contains("gen-existing"));
        verify(pptx, times(0)).buildModelConfig(any());
        verify(client, times(0)).startAsset(any(), any(), any(), any());

        // New requestKey without approval -> refuses, 0 official calls
        when(repo.findByUserIdAndProjectIdAndRequestKey(USER_ID, PROJECT_ID, "key-1"))
                .thenReturn(Optional.empty());
        String refused = imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null);
        assertTrue(refused.startsWith("Error:"));
        assertFalse(refused.contains("没有图片模型"));
        verify(pptx, times(0)).buildModelConfig(any());
        verify(client, times(0)).startAsset(any(), any(), any(), any());

        // Approved with matching prompt/requestKey -> calls official EXACTLY ONCE
        OfficialImagePermits.Scope imgScope = OfficialImagePermits.Scope.forImage(
                USER_ID, PROJECT_ID, CONV_ID, "claude", "key-1", "draw gavel", "16:9", null);
        String p1 = permits.issue(imgScope);
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, p1);
        String started = imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null);
        assertTrue(started.contains("PENDING"));
        assertTrue(sawOfficialFlag.get());
        verify(pptx, times(1)).buildModelConfig(null);
        verify(client, times(1)).startAsset(eq("svc-img-1"), eq("draw gavel"), eq("16:9"), any());

        // Replay same permit -> refuses, 0 additional official calls
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, p1);
        assertTrue(imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null).startsWith("Error:"));
        verify(pptx, times(1)).buildModelConfig(null);
        verify(client, times(1)).startAsset(any(), any(), any(), any());

        // Changed prompt -> refuses, 0 additional official calls
        String p2 = permits.issue(imgScope);
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, p2);
        assertTrue(imageTools.image_generate_asset("key-1", "DIFFERENT prompt", "16:9", null).startsWith("Error:"));
        verify(pptx, times(1)).buildModelConfig(null);
        verify(client, times(1)).startAsset(any(), any(), any(), any());

        // Expired permit -> refuses, 0 additional official calls
        String pExp = permits.issue(imgScope);
        clock.advance(Duration.ofMinutes(31));
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, pExp);
        assertTrue(imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null).startsWith("Error:"));
        verify(pptx, times(1)).buildModelConfig(null);
        verify(client, times(1)).startAsset(any(), any(), any(), any());

        // Switched account -> refuses, 0 additional official calls
        String pSwitch = permits.issue(imgScope);
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, pSwitch);
        assertTrue(imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null).startsWith("Error:"));
        db.put(OwnAiSelection.KEY_ACTIVE, "claude");
        verify(pptx, times(1)).buildModelConfig(null);
        verify(client, times(1)).startAsset(any(), any(), any(), any());

        // No balance -> AccountException propagates, client.startAsset called 0 additional times
        String p3 = permits.issue(imgScope);
        OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, p3);
        when(pptx.buildModelConfig(null))
                .thenThrow(new AccountException(AccountException.Kind.CONFLICT, "余额不足", "insufficient_credits"));
        assertThrows(AccountException.class,
                () -> imageTools.image_generate_asset("key-1", "draw gavel", "16:9", null));
        verify(client, times(1)).startAsset(any(), any(), any(), any());

        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            String msg = ev.getFormattedMessage();
            for (String s : List.of(p1, p2, pExp, pSwitch, p3, imgScope.contentDigest())) {
                assertFalse(msg.contains(s), "Permit/digest leaked in log: " + ev.getLoggerName());
            }
        }
    }

    @Test
    void pptxOutlineAndExportEditableRefuseWithoutPromptAndZeroOfficialCalls() {
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        PptxServiceClient client = mock(PptxServiceClient.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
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
        ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "deepseek-v4-pro"));

        String createRes = tools.pptx_outline("create", "年度报告", "zh", null, null);
        assertTrue(createRes.contains("要用官方 AI，请先生成整份 PPT 或换账户"));
        assertFalse(createRes.contains("没有图片模型"));

        String refineRes = tools.pptx_outline("refine", null, "zh", "svc-1", "加一页");
        assertTrue(refineRes.contains("要用官方 AI，请先生成整份 PPT 或换账户"));

        String exportRes = tools.pptx_export_editable("svc-1", "out", null);
        assertTrue(exportRes.contains("要用官方 AI，请先生成整份 PPT 或换账户"));

        verify(chatModelFactory, times(0)).ensurePaidAccess(any());
        verifyNoInteractions(client);
    }
}
