// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.config.AiModelProperties;
import com.checkba.repository.ImageAssetGenerationRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.pack.NativePackService;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tool-layer verification for {@code chatgpt-plan} and {@code claude-plan} on
 * {@link ImageAssetTools#image_generate_asset}, {@link PptxTools#pptx_outline}, and
 * {@link PptxTools#pptx_export_editable}: zero official calls without explicit permit,
 * one-shot consumption with permit, and immediate permit invalidation on sign-out or re-login.
 */
class PlanOfficialImageToolsTest {

    private static final Long USER_ID = 77L;
    private static final Long PROJECT_ID = 200L;
    private static final String CONV_ID = "conv-plan-img-tools";

    private MutableClock clock;
    private Map<String, String> db;
    private PlanPrograms planPrograms;
    private OwnAiSelection selection;
    private OwnAiRouting routing;
    private OfficialImagePermits permits;
    private ProjectMemberService memberService;
    private ChatModelFactory chatModelFactory;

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
        planPrograms = new PlanPrograms();
        installBothPlansReady();

        selection = new OwnAiSelection(accounts, settings, true, planPrograms, null);
        routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(10), planPrograms, null);
        permits = new OfficialImagePermits(clock, planPrograms);
        memberService = mock(ProjectMemberService.class);
        when(memberService.hasWritePermission(PROJECT_ID, USER_ID)).thenReturn(true);
        chatModelFactory = mock(ChatModelFactory.class);
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
        OfficialImageConfirmation.withdrawReplay(CONV_ID);
    }

    private void installBothPlansReady() {
        planPrograms.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                        List.of("/opt/homebrew/bin/codex"), "/data/ai-plans/codex", "0.177.4", PlanPrograms.PlanState.OK),
                PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                        List.of("/opt/homebrew/bin/claude"), "/data/ai-plans/claude", "2.1.355", PlanPrograms.PlanState.OK)
        ));
    }

    @Test
    void imageAssetAndOutlineExportGateBothPlansWithZeroOfficialCallsWithoutPermit() throws Exception {
        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            installBothPlansReady();
            selection.setActive(plan.id());

            ImageAssetGenerationRepository repo = mock(ImageAssetGenerationRepository.class);
            when(repo.findByUserIdAndProjectIdAndRequestKey(anyLong(), anyLong(), anyString())).thenReturn(Optional.empty());
            PptxServiceClient client = mock(PptxServiceClient.class);
            when(client.isHealthy()).thenReturn(true);
            when(client.createProject(anyString())).thenReturn("svc-plan-img");
            when(client.startAsset(anyString(), anyString(), anyString(), any())).thenReturn("task-plan-img");

            PptxTools pptx = mock(PptxTools.class);
            AtomicBoolean sawOfficialFlag = new AtomicBoolean(false);
            when(pptx.buildModelConfig(null)).thenAnswer(inv -> {
                sawOfficialFlag.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
                return PptxServiceClient.ModelConfig.builder().provider("openai").apiKey("k").apiBase("http://127.0.0.1").build();
            });

            EditorBridgeService bridge = mock(EditorBridgeService.class);
            when(bridge.getCurrentConversationId()).thenReturn(CONV_ID);
            ImageAssetTools imageTools = new ImageAssetTools(
                    repo, memberService, mock(ProjectFileService.class), client, pptx,
                    mock(ProjectStorageResolver.class), bridge,
                    mock(PlatformTransactionManager.class), mock(CloudStorageQuotaService.class));
            ReflectionTestUtils.setField(imageTools, "ownAiRouting", routing);
            ReflectionTestUtils.setField(imageTools, "officialImagePermits", permits);

            ProjectContextHolder.setProjectId(String.valueOf(PROJECT_ID));
            ProjectContextHolder.setUserId(USER_ID);
            ToolContextHolder.set(new ToolContext(PROJECT_ID, CONV_ID, USER_ID, "model-x"));

            String reqKey = "rk-plan-" + plan.id();
            // 1. Without consent -> refused, 0 official calls
            String refused = imageTools.image_generate_asset(reqKey, "庭审流程图", "16:9", null);
            assertTrue(refused.startsWith("Error:"), plan.id());
            verify(pptx, times(0)).buildModelConfig(any());
            verify(client, times(0)).startAsset(any(), any(), any(), any());

            // 2. Plan re-login/restart before replay invalidates permit -> refused, 0 official calls
            OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forImage(
                    USER_ID, PROJECT_ID, CONV_ID, plan.id(), reqKey, "庭审流程图", "16:9", null);
            String invalidatedPermit = permits.issue(scope);
            PlanProvider pp = plan.toPlanProvider().orElseThrow();
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(pp));
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, invalidatedPermit);
            assertTrue(imageTools.image_generate_asset(reqKey, "庭审流程图", "16:9", null).startsWith("Error:"));
            verify(pptx, times(0)).buildModelConfig(any());
            verify(client, times(0)).startAsset(any(), any(), any(), any());

            // 3. Expired permit -> refused, 0 official calls
            String expiredPermit = permits.issue(scope);
            clock.advance(Duration.ofMinutes(31));
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, expiredPermit);
            assertTrue(imageTools.image_generate_asset(reqKey, "庭审流程图", "16:9", null).startsWith("Error:"));
            verify(pptx, times(0)).buildModelConfig(any());
            verify(client, times(0)).startAsset(any(), any(), any(), any());

            // 4. Approved valid permit -> runs official EXACTLY ONCE; replay calls 0 additional times
            String validPermit = permits.issue(scope);
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, validPermit);
            String started = imageTools.image_generate_asset(reqKey, "庭审流程图", "16:9", null);
            assertTrue(started.contains("PENDING"), started);
            assertTrue(sawOfficialFlag.get());
            verify(pptx, times(1)).buildModelConfig(null);
            verify(client, times(1)).startAsset(eq("svc-plan-img"), eq("庭审流程图"), eq("16:9"), any());

            // Replay same permit -> refused, 0 additional calls
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.IMAGE, validPermit);
            assertTrue(imageTools.image_generate_asset(reqKey, "庭审流程图", "16:9", null).startsWith("Error:"));
            verify(pptx, times(1)).buildModelConfig(null);
            verify(client, times(1)).startAsset(any(), any(), any(), any());

            // 5. pptx_outline & pptx_export_editable refuse by default on both plans (0 official calls)
            NativePackService packs = mock(NativePackService.class);
            when(packs.isReady(anyString())).thenReturn(true);
            PptxServiceClient pptClient = mock(PptxServiceClient.class);
            PptxTools realPptx = new PptxTools(
                    pptClient, mock(ProjectFileService.class), mock(ProjectFileRepository.class),
                    bridge, mock(StorageServiceFactory.class), new AiModelProperties(),
                    mock(BackgroundTaskService.class), chatModelFactory, mock(PlatformAiChannel.class),
                    mock(ProjectStorageResolver.class), packs);
            ReflectionTestUtils.setField(realPptx, "ownAiRouting", routing);
            ReflectionTestUtils.setField(realPptx, "officialImagePermits", permits);

            assertTrue(realPptx.pptx_outline("create", "年度报告", "zh", null, null).contains("先生成整份 PPT"));
            assertTrue(realPptx.pptx_export_editable("svc-1", "out", null).contains("先生成整份 PPT"));
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            verifyNoInteractions(pptClient);
        }
    }
}
