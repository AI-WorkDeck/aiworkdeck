// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.config.AiModelProperties;
import com.checkba.model.ai.TaskInfo;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * pptx_generate 卡死 RUNNING 任务的修复：registerTask 之后如果 pptx-service 调用抛异常
 * （网络失败是真实触发场景），此前两条异常路径（外层 catch、DB 注册失败的内层 catch）
 * 直接 return 不碰 taskId——BackgroundTaskService 里那条 RUNNING 永久留着，
 * hasActiveTasks 恒为 true，前端进度卡永远转下去。
 */
class PptxToolsTest {

    private PptxServiceClient pptxServiceClient;
    private BackgroundTaskService backgroundTaskService;
    private ChatModelFactory chatModelFactory;
    private ProjectFileRepository projectFileRepository;
    private ProjectFileService projectFileService;
    private ProjectStorageResolver storageResolver;
    private PptxTools pptxTools;
    private PlatformAiChannel platformAiChannel;

    @Test
    void retiredQwenSelectionUsesCurrentProviderId() {
        when(chatModelFactory.resolveEffectiveModelId("qwen/qwen3.8-max")).thenReturn("qwen/qwen3.8-max-0902");
        org.junit.jupiter.api.Assertions.assertEquals("qwen/qwen3.8-max-0902",
                pptxTools.buildModelConfig("qwen/qwen3.8-max").getTextModel());
    }

    /** Refining an outline must run on the account that is active now, so its config goes with the request. */
    @Test
    void refineOutlineSendsTheCurrentModelConfig() throws Exception {
        when(chatModelFactory.resolveEffectiveModelId("model-now")).thenReturn("model-now");
        when(projectFileRepository.existsByProjectIdAndMetaJsonContaining(eq(1L), contains("svc-1"))).thenReturn(true);
        when(pptxServiceClient.refineOutline(anyString(), anyString(), anyString(), any()))
                .thenReturn(new cn.hutool.json.JSONObject().set("pages", new cn.hutool.json.JSONArray()));
        ToolContextHolder.set(new ToolContext(1L, "c", 1L, "model-now"));
        try {
            pptxTools.pptx_outline("refine", null, "zh", "svc-1", "add a page");
        } finally {
            ToolContextHolder.clear();
        }
        var config = org.mockito.ArgumentCaptor.forClass(PptxServiceClient.ModelConfig.class);
        verify(pptxServiceClient).refineOutline(eq("svc-1"), eq("add a page"), eq("zh"), config.capture());
        org.junit.jupiter.api.Assertions.assertEquals("model-now", config.getValue().getTextModel());
        org.junit.jupiter.api.Assertions.assertEquals("sk-test", config.getValue().getApiKey());
    }

    @Test
    void domesticPptUsesScopedGatewayAndBailianImageModel() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.resolveEffectiveModelId("qwen3.8-flash")).thenReturn("qwen3.8-flash");
        when(platformAiChannel.apiKey()).thenReturn("awdai_synthetic");
        when(platformAiChannel.isBailian()).thenReturn(true);
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://www.aiworkdeck.com/api/account/ai/v1");
        var config = pptxTools.buildModelConfig("qwen3.8-flash");
        org.junit.jupiter.api.Assertions.assertEquals("qwen3.8-flash", config.getTextModel());
        org.junit.jupiter.api.Assertions.assertEquals("qwen-image-3.0", config.getImageModel());
        org.junit.jupiter.api.Assertions.assertEquals("https://www.aiworkdeck.com/api/account/ai/v1", config.getApiBase());
        org.junit.jupiter.api.Assertions.assertEquals("awdai_synthetic", config.getApiKey());
        verify(chatModelFactory, never()).resolveOpenRouterApiKey();
    }

    /** Intl site: the configured open image model (platform.intl.ppt-image-model), not the closed default. */
    @Test
    void internationalPptUsesTheConfiguredIntlImageModel() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("deepseek/deepseek-v4");
        when(chatModelFactory.intlPptImageModel()).thenReturn("microsoft/mai-image-2.7-flash");
        when(pptxServiceClient.imageModalitiesSupport()).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("synthetic-openrouter-key");
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://openrouter.ai/api/v1");
        var config = pptxTools.buildModelConfig(null);
        org.junit.jupiter.api.Assertions.assertEquals("microsoft/mai-image-2.7-flash", config.getImageModel());
        org.junit.jupiter.api.Assertions.assertEquals("https://openrouter.ai/api/v1", config.getApiBase());
    }

    /** China site (Bailian) keeps qwen-image-3.0 and never asks for the intl model. */
    @Test
    void chinaSiteImageModelIsUnchanged() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("qwen3.8-flash");
        when(platformAiChannel.apiKey()).thenReturn("awdai_synthetic");
        when(platformAiChannel.isBailian()).thenReturn(true);
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://www.aiworkdeck.com/api/account/ai/v1");
        org.junit.jupiter.api.Assertions.assertEquals("qwen-image-3.0", pptxTools.buildModelConfig(null).getImageModel());
        verify(chatModelFactory, never()).intlPptImageModel();
        verify(pptxServiceClient, never()).imageModalitiesSupport();
    }

    /** Own OpenRouter key (either site): the image model is unchanged. */
    @Test
    void ownKeyImageModelIsUnchanged() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("deepseek/deepseek-v4");
        when(chatModelFactory.resolveOpenRouterApiKey()).thenReturn("sk-or-synthetic");
        when(chatModelFactory.resolveOpenRouterBaseUrl()).thenReturn("https://openrouter.ai/api/v1");
        org.junit.jupiter.api.Assertions.assertEquals(PptxServiceClient.IMAGE_MODEL, pptxTools.buildModelConfig(null).getImageModel());
        verify(chatModelFactory, never()).intlPptImageModel();
    }

    /** dev-board#2863: only the user's own account forbids redirects; every other channel's request stays as it was. */
    @Test
    void onlyTheOwnAccountForbidsRedirects() {
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("deepseek/deepseek-v4");
        when(chatModelFactory.resolveOpenRouterApiKey()).thenReturn("sk-or-synthetic");
        when(chatModelFactory.resolveOpenRouterBaseUrl()).thenReturn("https://openrouter.ai/api/v1");
        when(chatModelFactory.intlPptImageModel()).thenReturn("microsoft/mai-image-2.7-flash");
        when(pptxServiceClient.imageModalitiesSupport()).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("synthetic-openrouter-key");
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://openrouter.ai/api/v1");
        var routing = mock(com.checkba.service.ai.own.OwnAiRouting.class);
        when(routing.activeProviderId()).thenReturn("openrouter");
        when(routing.connection()).thenReturn(
                new com.checkba.service.ai.own.OwnAiRouting.Connection("https://openrouter.ai/api/v1", "own-synthetic"));
        org.springframework.test.util.ReflectionTestUtils.setField(pptxTools, "ownAiRouting", routing);
        for (var provider : java.util.List.of(AiModelProperties.Provider.AWD_CLOUD,
                AiModelProperties.Provider.OPENROUTER, AiModelProperties.Provider.OWN_ACCOUNT)) {
            when(chatModelFactory.resolveProvider()).thenReturn(provider);
            Object flag = pptxTools.buildModelConfig(null).toJson().get("no_redirects");
            org.junit.jupiter.api.Assertions.assertEquals(
                    provider == AiModelProperties.Provider.OWN_ACCOUNT ? Boolean.TRUE : null, flag, provider.name());
        }
    }

    /** An image-only model on a pack that still asks for text+image output would fail every slide: refuse first. */
    @Test
    void imageOnlyModelOnAnOldComponentIsRefused() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.AWD_CLOUD);
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("deepseek/deepseek-v4");
        when(chatModelFactory.intlPptImageModel()).thenReturn("microsoft/mai-image-2.7-flash");
        when(platformAiChannel.apiKey()).thenReturn("synthetic-openrouter-key");
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://openrouter.ai/api/v1");
        when(pptxServiceClient.imageModalitiesSupport()).thenReturn(false);
        var refused = org.junit.jupiter.api.Assertions.assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> pptxTools.buildModelConfig(null));
        org.junit.jupiter.api.Assertions.assertEquals("ai-ppt-component", refused.getFeature());
        when(pptxServiceClient.imageModalitiesSupport()).thenReturn(null);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> pptxTools.buildModelConfig(null));
    }

    @Test
    /** dev-board#2266: a zero-retention model on a PPT component without provider_routing is refused, not sent unfiltered. */
    void zeroRetentionModelOnAnOldPptComponentIsRefusedAndCounted() {
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("anthropic/claude-sonnet-5.5");
        when(chatModelFactory.privacyProviderJson(org.mockito.ArgumentMatchers.eq("anthropic/claude-sonnet-5.5"),
                anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn("{\"zdr\":true}");
        when(chatModelFactory.privacyProviderJson(org.mockito.ArgumentMatchers.eq(com.checkba.service.ai.PptxServiceClient.IMAGE_MODEL),
                anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn("{\"data_collection\":\"deny\"}");
        when(chatModelFactory.isZdrForced("anthropic/claude-sonnet-5.5")).thenReturn(true);
        long before = PptxTools.UNFILTERED_PPT_SENDS.get();
        when(pptxServiceClient.providerRoutingSupport()).thenReturn(false);
        var refused = org.junit.jupiter.api.Assertions.assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> pptxTools.buildModelConfig(null));
        org.junit.jupiter.api.Assertions.assertEquals("ai-ppt-component", refused.getFeature());
        org.junit.jupiter.api.Assertions.assertTrue(refused.getMessage().contains("PPT"), refused.getMessage());
        org.junit.jupiter.api.Assertions.assertEquals(before + 1, PptxTools.UNFILTERED_PPT_SENDS.get(), "old component counted");
        when(pptxServiceClient.providerRoutingSupport()).thenReturn(true);
        var config = pptxTools.buildModelConfig(null);
        org.junit.jupiter.api.Assertions.assertEquals("{\"zdr\":true}", config.getTextProviderRouting(), "a current component gets the filter");
        org.junit.jupiter.api.Assertions.assertEquals("{\"data_collection\":\"deny\"}", config.getImageProviderRouting(), "the image model's settings are handed over too");
        org.junit.jupiter.api.Assertions.assertEquals(before + 1, PptxTools.UNFILTERED_PPT_SENDS.get(), "new component not counted");
    }

    /** A real ChatModelFactory with the shipped ai.provider-routing (application.yml), for routing decisions. */
    private ChatModelFactory realRouting() throws Exception {
        var sources = new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("application", new org.springframework.core.io.ClassPathResource("application.yml"));
        var binder = new org.springframework.boot.context.properties.bind.Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(sources.get(0)));
        var routing = binder.bind("ai.provider-routing", com.checkba.config.AiProviderRoutingProperties.class).get();
        var settings = mock(com.checkba.service.SystemSettingService.class);
        when(settings.get(anyString(), org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> inv.getArgument(1));
        var real = new ChatModelFactory(new AiModelProperties(), settings, mock(PlatformAiChannel.class),
                mock(com.checkba.service.ai.PlatformCreditsGate.class), mock(com.checkba.service.ai.PlatformUsageAccountant.class),
                new com.checkba.service.ai.AuxModelResolver(settings, com.checkba.service.ai.AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(System.getProperty("java.io.tmpdir")), "test"));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(real, "setProviderRoutingForTest", routing, 30);
        when(chatModelFactory.privacyProviderJson(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(i -> real.privacyProviderJson(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3)));
        when(chatModelFactory.isZdrForced(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> real.isZdrForced(i.getArgument(0)));
        return real;
    }

    /**
     * dev-board#2266 review: a model that only PREFERS a provider (kimi-k3 → Wafer) is not zero-retention; on an old
     * component the deck is still made (only the preference is lost). A forced zero-retention model is refused.
     * Real routing from application.yml.
     */
    @Test
    void preferredProviderModelOnAnOldComponentIsSentAndOnlyZdrModelsAreRefused() throws Exception {
        var real = realRouting();
        org.junit.jupiter.api.Assertions.assertFalse(real.isZdrForced("moonshotai/kimi-k3"));
        when(pptxServiceClient.providerRoutingSupport()).thenReturn(false);
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("moonshotai/kimi-k3");
        var config = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> pptxTools.buildModelConfig(null));
        org.junit.jupiter.api.Assertions.assertNotNull(config.getTextProviderRouting(), "the preference object exists; an old component just ignores it");
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("anthropic/claude-sonnet-5.5");
        var refused = org.junit.jupiter.api.Assertions.assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> pptxTools.buildModelConfig(null));
        org.junit.jupiter.api.Assertions.assertEquals(com.checkba.service.pack.PackText.get("pptComponentOutdated"), refused.getMessage());
    }

    /** dev-board#2266 review: a component that cannot be asked (starting, busy, down) is not called "too old". */
    @Test
    void zeroRetentionModelWhenTheComponentCannotBeAskedSaysNotResponding() throws Exception {
        realRouting();
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("anthropic/claude-sonnet-5.5");
        when(pptxServiceClient.providerRoutingSupport()).thenReturn(null);
        long before = PptxTools.UNFILTERED_PPT_SENDS.get();
        var refused = org.junit.jupiter.api.Assertions.assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> pptxTools.buildModelConfig(null));
        org.junit.jupiter.api.Assertions.assertEquals(com.checkba.service.pack.PackText.get("pptComponentNotResponding"), refused.getMessage());
        org.junit.jupiter.api.Assertions.assertEquals(before, PptxTools.UNFILTERED_PPT_SENDS.get(), "not counted as an old component");
    }

    /** No zero-retention routing for the model: an old component keeps working (nothing to filter). */
    @Test
    void anOrdinaryModelOnAnOldPptComponentStillWorks() {
        when(chatModelFactory.resolveEffectiveModelId(null)).thenReturn("deepseek/deepseek-v4");
        when(pptxServiceClient.providerRoutingSupport()).thenReturn(false);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> pptxTools.buildModelConfig(null));
    }

    private EditorBridgeService editorBridgeService;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() {
        pptxServiceClient = mock(PptxServiceClient.class);
        projectFileService = mock(ProjectFileService.class);
        stubAvailablePlace();
        projectFileRepository = mock(ProjectFileRepository.class);
        when(projectFileRepository.findByProjectIdOrderBySortOrderAsc(anyLong()))
                .thenReturn(Collections.emptyList());
        editorBridgeService = mock(EditorBridgeService.class);
        StorageServiceFactory storageServiceFactory = mock(StorageServiceFactory.class);
        com.checkba.config.AiModelProperties aiModelProperties = mock(AiModelProperties.class);
        when(aiModelProperties.getOpenRouter()).thenReturn(new AiModelProperties.OpenRouter());
        backgroundTaskService = mock(BackgroundTaskService.class);
        chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.modelForOtherProcess(any())).thenAnswer(i -> i.getArgument(0));
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(chatModelFactory.resolveOpenRouterApiKey()).thenReturn("sk-test");
        when(chatModelFactory.resolveOpenRouterBaseUrl()).thenReturn("https://openrouter.ai/api/v1");
        when(chatModelFactory.resolveDefaultModel()).thenReturn("deepseek/deepseek-v4");
        platformAiChannel = mock(PlatformAiChannel.class);
        storageResolver = mock(ProjectStorageResolver.class);
        when(storageResolver.resolve(anyString())).thenReturn(tmp.resolve("out.pptx"));

        pptxTools = new PptxTools(pptxServiceClient, projectFileService, projectFileRepository,
                editorBridgeService, storageServiceFactory, aiModelProperties, backgroundTaskService,
                chatModelFactory, platformAiChannel, storageResolver,
                mock(com.checkba.service.pack.NativePackService.class));
    }

    private void stubAvailablePlace() {
        when(projectFileService.availablePlace(any(), any(), anyString())).thenAnswer(call ->
                new ProjectFileService.NewFilePlace(call.getArgument(2), "projects/" + call.getArgument(0) + "/" + call.getArgument(2)));
    }

    @Test
    void cloudPptCannotReuseCachedKeyWithoutCredits() {
        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.AWD_CLOUD);
        when(pptxServiceClient.isHealthy()).thenReturn(true);
        org.mockito.Mockito.doThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.CONFLICT, "请充值", "no_credits"))
                .when(chatModelFactory).ensurePaidAccess(any());

        var error = org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.account.AccountException.class,
                () -> pptxTools.performPptGenerationWithProgress(
                        "尽调汇报", 42L, null, "报告", null, "zh",
                        "deepseek/deepseek-v4", "conv-1", 7L, false));

        org.junit.jupiter.api.Assertions.assertEquals("no_credits", error.getReason());
        verify(platformAiChannel, never()).apiKey();
        verify(pptxServiceClient, never()).generatePptxWithProgress(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(backgroundTaskService, never()).registerTask(any(), any(), any(), any());
    }

    @Test
    @DisplayName("修复：pptx-service 网络失败（外层 catch）时已注册的后台任务被标记失败，不再永久卡在 RUNNING")
    void outerCatchFailsRegisteredTaskOnServiceException() {
        when(pptxServiceClient.isHealthy()).thenReturn(true);
        when(backgroundTaskService.registerTask(eq("conv-1"), eq(7L),
                eq(TaskInfo.TaskType.PPTX_GENERATE), any())).thenReturn("task-1");
        when(pptxServiceClient.generatePptxWithProgress(anyString(), anyString(), any(), anyString(),
                any(), anyBoolean(), any()))
                .thenThrow(new RuntimeException("Connection refused: pptx-service"));

        String result = pptxTools.performPptGenerationWithProgress(
                "尽调汇报", 42L, null, "报告", null, "zh",
                "deepseek/deepseek-v4", "conv-1", 7L, false);

        assertTrue(result.contains("PPTX 生成过程中出错"), result);
        assertTrue(result.contains("Connection refused"), result);
        verify(backgroundTaskService).failTask(eq("task-1"), contains("Connection refused"));
    }

    @Test
    @DisplayName("修复：文件已生成但 DB 注册失败（内层 catch）时同样标记后台任务失败")
    void innerCatchFailsRegisteredTaskWhenDbRegistrationThrows() throws Exception {
        PptxServiceClient.PptxGenerationResult ok = new PptxServiceClient.PptxGenerationResult();
        ok.setSuccess(true);
        ok.setProjectId("proj-1");
        ok.setPagesCount(5);
        ok.setEditable(true);

        when(pptxServiceClient.isHealthy()).thenReturn(true);
        when(backgroundTaskService.registerTask(eq("conv-1"), eq(7L),
                eq(TaskInfo.TaskType.PPTX_GENERATE), any())).thenReturn("task-2");
        when(pptxServiceClient.generatePptxWithProgress(anyString(), anyString(), any(), anyString(),
                any(), anyBoolean(), any())).thenAnswer(call -> {
            Files.write(Path.of((String) call.getArgument(3)), "fake pptx bytes".getBytes()); // pptx-service 已经写到本地
            return ok;
        });
        when(projectFileService.createOrUpdateFile(any(), any(), anyString(), anyString(),
                any(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("DB 写入失败"));

        String result = pptxTools.performPptGenerationWithProgress(
                "尽调汇报", 42L, null, "报告", null, "zh",
                "deepseek/deepseek-v4", "conv-1", 7L, false);

        assertTrue(result.contains("PPTX 已生成但注册到数据库失败"), result);
        verify(backgroundTaskService).failTask(eq("task-2"), contains("DB 写入失败"));
    }

    @Test
    @DisplayName("无 conversationId/userId 时未注册任务，异常路径不应调用 failTask（没有 taskId 可标）")
    void noTaskRegisteredWhenConversationMissing() {
        when(pptxServiceClient.isHealthy()).thenReturn(true);
        when(pptxServiceClient.generatePptxSync(anyString(), anyString(), any(), anyString(), any(), anyBoolean()))
                .thenThrow(new RuntimeException("网络错误"));

        String result = pptxTools.performPptGenerationWithProgress(
                "尽调汇报", 42L, null, "报告", null, "zh",
                "deepseek/deepseek-v4", null, null, false);

        assertTrue(result.contains("PPTX 生成过程中出错"), result);
        verify(backgroundTaskService, never()).failTask(any(), any());
        verify(backgroundTaskService, never()).registerTask(any(), any(), any(), any());
    }

    /** 生成服务把文件写到调用方给的临时文件，定名后落在 out.pptx；登记返回 registered（null 表示登记抛错）。 */
    private String generateInto(com.checkba.model.entity.ProjectFile registered) throws Exception {
        PptxServiceClient.PptxGenerationResult ok = new PptxServiceClient.PptxGenerationResult();
        ok.setSuccess(true);
        ok.setProjectId("proj-1");
        ok.setPagesCount(5);
        when(pptxServiceClient.isHealthy()).thenReturn(true);
        when(backgroundTaskService.registerTask(any(), any(), any(), any())).thenReturn("task-9");
        // doAnswer：本方法会被同一条测试调两次，when(...) 的写法在第二次打桩时会先执行上一次的应答
        org.mockito.Mockito.doAnswer(i -> { Files.write(Path.of((String) i.getArgument(3)), new byte[]{1, 2, 3}); return ok; })
                .when(pptxServiceClient).generatePptxWithProgress(anyString(), anyString(), any(), anyString(), any(), anyBoolean(), any());
        var saving = when(projectFileService.createOrUpdateFile(any(), any(), anyString(), anyString(), any(), anyString(), anyString(), any()));
        if (registered == null) saving.thenThrow(new RuntimeException("/Users/x/Application Support/data/out.pptx: DB 写入失败"));
        else saving.thenReturn(registered);
        return pptxTools.performPptGenerationWithProgress("尽调汇报", 42L, null, "报告", null, "zh",
                "deepseek/deepseek-v4", "conv-1", 7L, false);
    }

    @Test
    @DisplayName("登记成功后收尾出错：生成的 PPT 不许删，也不说成失败")
    void aFailureAfterRegistrationKeepsTheFile() throws Exception {
        org.mockito.Mockito.doThrow(new RuntimeException("SSE closed")).when(editorBridgeService)
                .sendClientAction(eq("refresh_files"), any(), any());
        var row = new com.checkba.model.entity.ProjectFile();
        row.setId(77L);
        row.setName("报告.pptx");
        String result = generateInto(row);
        org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(tmp.resolve("out.pptx")));
        assertTrue(result.contains("77") && !result.startsWith("错误"), result);
        verify(editorBridgeService).sendClientAction(eq("refresh_files"), any(), any());
        var shown = com.checkba.service.ai.PptOutcome.payload(result, null);
        org.junit.jupiter.api.Assertions.assertEquals("succeeded", shown.get("status"), "界面收到的结果也不能是失败");
        org.junit.jupiter.api.Assertions.assertEquals(77L, shown.get("fileId"));
        verify(backgroundTaskService, never()).failTask(any(), any());
    }

    @Test
    @DisplayName("登记没成功：删掉自己生成的；路径已被别的登记占着（含回收站）就不删；文案不带路径")
    void onlyAnUnreferencedFileIsRemoved() throws Exception {
        String result = generateInto(null);
        assertTrue(!Files.exists(tmp.resolve("out.pptx")), "没人登记的要清掉");
        assertTrue(result.startsWith("错误") && result.contains("DB 写入失败") && !result.contains("Support"), result);
        verify(backgroundTaskService).failTask(eq("task-9"), org.mockito.ArgumentMatchers.argThat(m -> !m.contains("Support")));

        when(projectFileRepository.existsByProjectIdAndParentIdAndNameIncludingDeleted(42L, null, "报告.pptx")).thenReturn(true);
        org.mockito.Mockito.reset(projectFileService);
        stubAvailablePlace();
        generateInto(null);
        assertTrue(Files.exists(tmp.resolve("out.pptx")));
    }
}
