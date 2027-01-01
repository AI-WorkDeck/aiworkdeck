// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.service.SystemSettingService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * ChatModelFactory 供应商路由测试。
 *
 * 回归背景：管理后台把供应商写入 system_setting 的 ai.activeProvider，
 * 但工厂此前只读 application.yml 的静态配置；且 provider=OPENROUTER 时
 * 空 modelId / 非白名单 modelId 会静默回退到本地 Ollama，导致配好
 * OpenRouter key 后仍然连不上 AI（Connection refused :11434）。
 */
class ChatModelFactoryTest {
    /** Official channels always hand back the OpenRouter transport; the declared type is the shared interface (dev-board#2863). */
    private static OpenRouterStreamingChatModel openRouter(CancellableStreamingChatModel model) {
        return (OpenRouterStreamingChatModel) model;
    }


    private AiModelProperties properties;
    private SystemSettingService systemSettingService;
    private ChatModelFactory factory;
    private PlatformAiChannel platformAiChannel;
    private PlatformUsageAccountant usageAccountant;
    private PlatformCreditsGate creditsGate;

    @BeforeEach
    void setUp() {
        properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("sk-or-static-key");
        systemSettingService = mock(SystemSettingService.class);
        // 默认：DB 无该配置时返回调用方给的默认值
        when(systemSettingService.get(anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(1));
        platformAiChannel = mock(PlatformAiChannel.class);
        usageAccountant = mock(PlatformUsageAccountant.class);
        when(platformAiChannel.connection()).thenAnswer(inv -> {
            String key = platformAiChannel.apiKey();
            return new PlatformAiKeyService.Resolved(key, key == null ? "none" : PlatformAiKeyCipher.fingerprint(key), null,
                    platformAiChannel.isBailian() ? "bailian" : "openrouter",
                    platformAiChannel.baseUrl(properties.getOpenRouter().getBaseUrl()), null);
        });
        // 余额闸默认放行：本类测的是路由，闸门自身的判据在 PlatformCreditsGateTest
        creditsGate = mock(PlatformCreditsGate.class);
        // AuxModelResolver 用真实实例（无状态的两依赖纯类）：辅助模型 ID 的解析
        // 只许有一处口径，用 mock 会让这里的断言测不到真实回退链。
        factory = new ChatModelFactory(properties, systemSettingService, platformAiChannel,
                creditsGate, usageAccountant,
                new AuxModelResolver(systemSettingService, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(
                        mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(
                                System.getProperty("java.io.tmpdir")),
                        "test"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"sync", "stream", "bounded", "aux", "writing", "automatic-writing", "review", "explicit-platform"})
    void platformConsumersFreezeCredentialEndpointAndCacheIdentityTogether(String consumer) throws Exception {
        setDbProvider("AWD_CLOUD");
        var domesticAuth = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var internationalAuth = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var domestic = snapshotServer(domesticAuth);
        var international = snapshotServer(internationalAuth);
        try {
            String cnBase = "http://127.0.0.1:" + domestic.getAddress().getPort() + "/v1";
            String intlBase = "http://127.0.0.1:" + international.getAddress().getPort() + "/v1";
            properties.getOpenRouter().setBaseUrl(intlBase);
            var first = new PlatformAiKeyService.Resolved("awdai_account-a", "snapshot-a", null, "bailian", cnBase, null);
            var second = new PlatformAiKeyService.Resolved("sk-or-account-b", "snapshot-b", null);
            // Separate legacy getters already see B. The first atomic snapshot still belongs to A.
            when(platformAiChannel.apiKey()).thenReturn(second.apiKey());
            when(platformAiChannel.baseUrl(anyString())).thenReturn(intlBase);
            when(platformAiChannel.keyFingerprint()).thenReturn(second.fingerprint());
            doReturn(first, second, second).when(platformAiChannel).connection();
            clearInvocations(platformAiChannel);
            java.util.function.Supplier<Object> create = () -> PlatformAiUserScope.call(72L, () -> switch (consumer) {
                case "sync" -> factory.getChatModel("anthropic/claude-sonnet-5");
                case "stream" -> factory.getStreamingChatModel("anthropic/claude-sonnet-5");
                case "bounded" -> factory.getChatModel("anthropic/claude-sonnet-5", java.time.Duration.ofSeconds(3));
                case "aux" -> factory.getAuxChatModel();
                case "writing" -> factory.getWritingModel(java.time.Duration.ofSeconds(3));
                case "automatic-writing" -> factory.getAutomaticWritingModel(java.time.Duration.ofSeconds(3));
                case "review" -> factory.getAutomaticWritingReviewModel(java.time.Duration.ofSeconds(3), 0);
                case "explicit-platform" -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(3), 100).model();
                default -> throw new AssertionError(consumer);
            });
            Object a = create.get(); Object b = create.get();
            assertNotSame(a, b, "Account A's model must not be cached under account B's fingerprint");
            if (java.util.Set.of("sync", "stream", "aux").contains(consumer)) assertSame(b, create.get());
            invokeSnapshotModel(a); invokeSnapshotModel(b);
            assertEquals(java.util.List.of("Bearer awdai_account-a"), domesticAuth);
            assertEquals(java.util.List.of("Bearer sk-or-account-b"), internationalAuth);
            verify(platformAiChannel, never()).apiKey();
            verify(platformAiChannel, never()).baseUrl(anyString());
            verify(platformAiChannel, never()).keyFingerprint();
            verify(creditsGate, atLeast(2)).ensureCredits(72L);
            verify(usageAccountant, atLeast(2)).ensureBaselineAsync(72L);
        } finally { domestic.stop(0); international.stop(0); }
    }

    /** Patrol 20261202-2010: the autocomplete consent text named Kimi K3 on the China platform, which never uses it. */
    @Test
    void autocompleteReviewerNamesFollowTheChannelThatReceivesTheText() {
        setDbProvider("AWD_CLOUD");
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", mock(PlatformModelCatalog.class));
        when(platformAiChannel.isBailian()).thenReturn(true);
        assertEquals(java.util.List.of("Qwen3.8 Max", "Qwen3.8 Flash"), factory.automaticWritingReviewModelNames());
        when(platformAiChannel.isBailian()).thenReturn(false);
        assertEquals(java.util.List.of("Kimi K3", "Grok 4.3"), factory.automaticWritingReviewModelNames());
        setDbProvider("OPENROUTER");
        assertEquals(java.util.List.of("Kimi K3", "Qwen3.8 Max"), factory.automaticWritingReviewModelNames());
    }

    /** Patrol 20261203-0430: decision assistance was offered on the China platform, where PRIVACY.md says it never runs. */
    @Test
    void decisionAssistIsUnavailableOnTheBailianChannel() {
        setDbProvider("AWD_CLOUD");
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", mock(PlatformModelCatalog.class));
        when(platformAiChannel.isBailian()).thenReturn(true);
        assertFalse(factory.decisionAssistAvailable());
        when(platformAiChannel.isBailian()).thenReturn(false);
        assertTrue(factory.decisionAssistAvailable());
    }

    @Test
    void decisionUsesSnapshotProviderEvenIfTheCurrentSiteHasChanged() {
        setDbProvider("AWD_CLOUD");
        var domestic = new PlatformAiKeyService.Resolved("awdai_account-a", "a", null, "bailian", "https://www.aiworkdeck.com/api/account/ai/v1", null);
        var international = new PlatformAiKeyService.Resolved("sk-or-account-b", "b", null);
        doReturn(domestic, international).when(platformAiChannel).connection();
        clearInvocations(platformAiChannel);
        assertNull(factory.decisionCredentials("anthropic/claude-sonnet-5", AiModelProperties.Provider.AWD_CLOUD));
        var next = factory.decisionCredentials("anthropic/claude-sonnet-5", AiModelProperties.Provider.AWD_CLOUD);
        assertEquals(international.apiKey(), next.apiKey());
        assertEquals(properties.getOpenRouter().getBaseUrl(), next.baseUrl());
        verify(platformAiChannel, never()).apiKey();
        verify(platformAiChannel, never()).baseUrl(anyString());
    }

    private static com.sun.net.httpserver.HttpServer snapshotServer(java.util.List<String> authorization) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
            var request = new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody());
            boolean stream = request.path("stream").asBoolean();
            String response = stream
                    ? "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    : "{\"id\":\"snapshot\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start(); return server;
    }

    private static void invokeSnapshotModel(Object model) throws Exception {
        if (model instanceof ChatLanguageModel synchronous) {
            assertEquals("ok", synchronous.generate("synthetic")); return;
        }
        var done = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var text = new StringBuilder();
        ((StreamingChatLanguageModel) model).generate(java.util.List.of(dev.langchain4j.data.message.UserMessage.from("synthetic")),
                new dev.langchain4j.model.StreamingResponseHandler<dev.langchain4j.data.message.AiMessage>() {
                    public void onNext(String token) { text.append(token); }
                    public void onComplete(dev.langchain4j.model.output.Response<dev.langchain4j.data.message.AiMessage> response) { done.countDown(); }
                    public void onError(Throwable error) { failure.set(error); done.countDown(); }
                });
        assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertNull(failure.get()); assertEquals("ok", text.toString());
    }

    @Test
    void captureAuxiliaryUsesAccountPlatformAndExactAuxiliaryEvenWithLocalChat() {
        setDbProvider("OLLAMA");
        when(platformAiChannel.apiKey()).thenReturn("synthetic-per-user-key");
        var chosen=PlatformAiUserScope.call(7L,()->factory.getPlatformAuxChatModel(java.time.Duration.ofSeconds(3),700,true));
        // intl account is open-weight only: photo/video organising uses the intl vision model under the intl policy
        assertEquals(AllowedModels.KIMI_K3.getModelId(),chosen.modelId());
        assertInstanceOf(StreamBackedChatModel.class,DsmlSafeChatModel.unwrap(chosen.model()));
        assertEquals(chosen.modelId(),((StreamBackedChatModel)DsmlSafeChatModel.unwrap(chosen.model())).delegate().modelName());
        verify(creditsGate).ensureCredits(7L);verify(usageAccountant).ensureBaselineAsync(7L);
        assertNull(PlatformAiUserScope.current());
    }

    @Test
    void captureAuxiliaryUnderZeroRetentionRefusesImagesAndSendsTextToTheZeroRetentionHelper() {
        setDbProvider("OLLAMA");
        when(platformAiChannel.apiKey()).thenReturn("synthetic-per-user-key");
        helperRouting();
        properties.getOpenRouter().setDefaultModel("anthropic/claude-sonnet-5.5");
        var timeout = java.time.Duration.ofSeconds(3);
        // intl: images go to the intl vision model (Kimi K3, zero-retention hosts) instead of being refused
        var vision = PlatformAiUserScope.call(7L, () -> factory.getPlatformAuxChatModel(timeout, 700, true));
        assertEquals("moonshotai/kimi-k3", vision.modelId());
        var text = PlatformAiUserScope.call(7L, () -> factory.getPlatformAuxChatModel(timeout, 700, false));
        assertEquals("deepseek/deepseek-v4-flash", text.modelId(), "dev-board#2280：音频转写文字走零留存辅助模型");
    }

    @Test
    void captureAuxiliaryRejectsMissingIdentityMachineKeyAndUnsupportedVisionWithoutFallback() {
        var timeout=java.time.Duration.ofSeconds(3);
        assertThrows(com.checkba.service.account.AccountException.class,()->factory.getPlatformAuxChatModel(timeout,700,true));
        when(platformAiChannel.usesMachineKey(7L)).thenReturn(true);
        assertThrows(com.checkba.service.account.AccountException.class,()->PlatformAiUserScope.call(7L,()->factory.getPlatformAuxChatModel(timeout,700,true)));
        when(platformAiChannel.usesMachineKey(7L)).thenReturn(false);
        when(systemSettingService.get(eq("ai.auxModel"),any())).thenReturn("deepseek/deepseek-v4-flash");
        // cn: a non-vision auxiliary is refused for images, no fallback (intl uses its own vision model instead)
        when(platformAiChannel.isBailian()).thenReturn(true);
        assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,()->PlatformAiUserScope.call(7L,()->factory.getPlatformAuxChatModel(timeout,700,true)));
        verify(creditsGate).ensureCredits(7L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void captureAuxiliaryUsesSiteCatalogueAndFrozenEndpointWithoutRetryOrMainModelFallback(boolean domestic) throws Exception {
        setDbProvider("OLLAMA");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var request = new java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        var bearer = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody()));
            byte[] body = "{\"error\":{\"message\":\"synthetic unavailable\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            properties.getOpenRouter().setBaseUrl(domestic ? "http://127.0.0.1:1/forbidden" : endpoint);
            doReturn(new PlatformAiKeyService.Resolved("synthetic-account-72", "snapshot", null,
                    domestic ? "bailian" : "openrouter", domestic ? endpoint : null, null)).when(platformAiChannel).connection();
            when(platformAiChannel.isBailian()).thenReturn(domestic);   // same source as the key in real life: the site
            // intl is open-weight only: vision organising uses the intl vision model (Kimi K3)
            String modelId = domestic ? "qwen3.8-flash" : AllowedModels.KIMI_K3.getModelId();
            var catalogue = mock(PlatformModelCatalog.class);
            when(catalogue.model(modelId)).thenReturn(new PlatformModelCatalog.Model(
                    modelId, "Flash", "Provider", 100000, 4000, true, true, 0.1, 0.2, false));
            org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
            var selected = PlatformAiUserScope.call(72L, () -> factory.getPlatformAuxChatModel(java.time.Duration.ofSeconds(2), 700, true));
            assertEquals(modelId, selected.modelId());
            assertThrows(RuntimeException.class, () -> selected.model().generate("synthetic"));
            assertEquals(1, calls.get());
            assertEquals("Bearer synthetic-account-72", bearer.get());
            assertEquals(modelId, request.get().path("model").asText());
            assertEquals(700, request.get().path("max_tokens").asInt());
            verify(catalogue, never()).resolve(anyString());
            verify(platformAiChannel, never()).apiKey();
            when(catalogue.model(modelId)).thenReturn(new PlatformModelCatalog.Model(
                    modelId, "Flash", "Provider", 100000, 4000, true, false, 0.1, 0.2, false));
            assertThrows(com.checkba.exception.FeatureNotConfiguredException.class, () -> PlatformAiUserScope.call(72L,
                    () -> factory.getPlatformAuxChatModel(java.time.Duration.ofSeconds(2), 700, true)));
            when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("unavailable/explicit-aux");
            assertThrows(com.checkba.exception.FeatureNotConfiguredException.class, () -> PlatformAiUserScope.call(72L,
                    () -> factory.getPlatformAuxChatModel(java.time.Duration.ofSeconds(2), 700, false)));
            assertEquals(1, calls.get());
        } finally { server.stop(0); }
    }

    @Test
    void automaticWritingUsesDefaultModelWhileManualWritingKeepsAuxiliary() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("qwen/qwen3.7-flash");
        var timeout = java.time.Duration.ofSeconds(2);
        assertEquals("deepseek/deepseek-v4-flash", factory.getAutomaticWritingModel(timeout).modelName());
        assertEquals("qwen/qwen3.7-flash", factory.getWritingModel(timeout).modelName());
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("vendor/invalid-aux");
        assertEquals("deepseek/deepseek-v4-flash", factory.getAutomaticWritingModel(timeout).modelName());
    }

    @Test
    void automaticWritingRejectsInvalidDefaultWithoutAuxiliaryOrPlatformFallback() {
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("vendor/invalid-main");
        for (String provider : new String[]{"OPENROUTER", "AWD_CLOUD", "OLLAMA"}) {
            setDbProvider(provider);
            assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                    () -> factory.getAutomaticWritingModel(java.time.Duration.ofSeconds(2)));
        }
        verify(platformAiChannel, never()).apiKey();
    }

    @Test
    void automaticWritingRetainsConfiguredMainReasoningEffort() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        var reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("deepseek/deepseek-v4-flash")); reasoning.setEffortDefault("medium");
        factory.setReasoningPropertiesForTest(reasoning);
        assertEquals("medium", openRouter(factory.getAutomaticWritingModel(java.time.Duration.ofSeconds(2))).reasoningEffort());
        assertNull(openRouter(factory.getWritingModel(java.time.Duration.ofSeconds(2))).reasoningEffort());
    }

    /** Asking whether a level can be sent is not a use: no balance check, no consent gate, no key fetched for a listed-out model. */
    @Test
    void reasoningLevelsAreOfferedOnlyWhereTheyReachTheModel() {
        var reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        var all = java.util.List.of("low", "medium", "high");
        setDbProvider("OPENROUTER");
        assertEquals(all, factory.reasoningEfforts("moonshotai/kimi-k3"));
        assertEquals(java.util.List.of(), factory.reasoningEfforts("deepseek/deepseek-v4-flash"));

        setDbProvider("AWD_CLOUD");
        clearInvocations(platformAiChannel);
        assertEquals(java.util.List.of(), factory.reasoningEfforts("deepseek/deepseek-v4-flash"));
        verify(platformAiChannel, never()).connection();
        doReturn(new PlatformAiKeyService.Resolved("sk-or-a", "a", null), new PlatformAiKeyService.Resolved("awdai_a", "a", null))
                .when(platformAiChannel).connection();
        assertEquals(all, factory.reasoningEfforts("moonshotai/kimi-k3"));
        assertEquals(java.util.List.of(), factory.reasoningEfforts("moonshotai/kimi-k3"), "the website gateway drops the level");
        when(platformAiChannel.isBailian()).thenReturn(true);
        assertEquals(java.util.List.of(), factory.reasoningEfforts("moonshotai/kimi-k3"));
    }

    @Test
    void automaticWritingHonorsExistingRoutingOnlyWhenConfiguredForMainModel() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("moonshotai/kimi-k3");
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("moonshotai/kimi-k3");
        var reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        var routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setEnabled(true); routing.setSort("throughput");
        routing.setQuantizations(java.util.List.of("fp8")); routing.setAllowFallbacks(false);
        factory.setProviderRoutingForTest(routing, 9);
        var timeout = java.time.Duration.ofSeconds(2);
        var expected = new OpenRouterStreamingChatModel.ProviderRouting("throughput", java.util.List.of("fp8"), false, 9);
        assertEquals(expected, openRouter(factory.getAutomaticWritingModel(timeout)).providerRouting());
        assertEquals("medium", openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        assertEquals(expected, openRouter(factory.getAutomaticWritingReviewModel(timeout, 0)).providerRouting());
        assertNull(openRouter(factory.getAutomaticWritingReviewModel(timeout, 1)).providerRouting());
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3", AllowedModels.QWEN_3_8_MAX.getModelId()));
        assertEquals(expected, openRouter(factory.getAutomaticWritingReviewModel(timeout, 1)).providerRouting());
        assertEquals("low", openRouter(factory.getAutomaticWritingReviewModel(timeout, 1)).reasoningEffort());
        assertNull(openRouter(factory.getWritingModel(timeout)).providerRouting(), "Manual writing retains its existing route policy");
        routing.setEnabled(false);
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).providerRouting());
        assertNull(openRouter(factory.getAutomaticWritingReviewModel(timeout, 0)).providerRouting());
        assertNull(openRouter(factory.getAutomaticWritingReviewModel(timeout, 1)).providerRouting());
        routing.setEnabled(true);
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).providerRouting(), "Do not extend the configured model list");
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(java.util.List.of());
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).providerRouting());
    }

    @Test
    void automaticGenerationReasoningRetainsExplicitConfigurationAndDefaults() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        var reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        var timeout = java.time.Duration.ofSeconds(2);
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        assertNull(openRouter(factory.getWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(java.util.List.of("deepseek/deepseek-v4-flash"));
        for (String effort : java.util.List.of("high", "xhigh", "none")) {
            reasoning.setEffortDefault(effort);
            assertEquals(effort, openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        }
        reasoning.setEffortDefault("invalid");
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(java.util.List.of());
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(null);
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("qwen/qwen3.7-flash");
        assertNull(openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
    }

    @Test
    void automaticReviewersAreFixedIndependentModelsWithExplicitLowReasoning() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        var reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("deepseek/deepseek-v4-flash", "moonshotai/kimi-k3", "qwen/qwen3.8-max"));
        reasoning.setEffortDefault("high"); factory.setReasoningPropertiesForTest(reasoning);
        var timeout = java.time.Duration.ofSeconds(2);
        for (int reviewer = 0; reviewer < 2; reviewer++) {
            var model = openRouter(factory.getAutomaticWritingReviewModel(timeout, reviewer));
            assertEquals(reviewer == 0 ? AllowedModels.KIMI_K3.getModelId() : AllowedModels.QWEN_3_8_MAX.getModelId(), model.modelName());
            assertEquals(reviewer == 0 ? "high" : "low", model.reasoningEffort());
            assertNotSame(model, factory.getAutomaticWritingReviewModel(timeout, reviewer));
        }
        assertEquals("high", openRouter(factory.getAutomaticWritingModel(timeout)).reasoningEffort());
        reasoning.setModels(java.util.List.of());
        assertEquals("high", openRouter(factory.getAutomaticWritingReviewModel(timeout, 0)).reasoningEffort());
        assertEquals("low", openRouter(factory.getAutomaticWritingReviewModel(timeout, 1)).reasoningEffort());
        for (int invalid : new int[]{-1, 2, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> factory.getAutomaticWritingReviewModel(timeout, invalid));
        setDbProvider("OLLAMA");
        for (int reviewer : new int[]{0, 1}) assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> factory.getAutomaticWritingReviewModel(timeout, reviewer));
        verify(platformAiChannel, never()).apiKey();
    }

    @Test
    void automaticReviewersRejectSubstitutedTargetsBeforeProvisioning() {
        var guarded = spy(factory);
        for (int reviewer : new int[]{0, 1}) {
            String requested = reviewer == 0 ? AllowedModels.KIMI_K3.getModelId() : AllowedModels.QWEN_3_8_MAX.getModelId();
            doReturn(new ChatModelFactory.ResolvedTarget(AiModelProperties.Provider.AWD_CLOUD,
                    AllowedModels.QWEN_3_7_FLASH.getModelId())).when(guarded).resolveTarget(requested, true);
            assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                    () -> guarded.getAutomaticWritingReviewModel(java.time.Duration.ofSeconds(2), reviewer));
        }
        verify(platformAiChannel, never()).apiKey();
    }

    @Test
    void desktopNeverUsesLegacyOrEnvironmentKeyForCloudCalls() {
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "localMode", true);
        setDbProvider("OPENROUTER");
        properties.getOpenRouter().setApiKey("legacy-key-must-not-be-used");
        doThrow(com.checkba.service.account.AccountRequired.exception("platform_ai", "Sign in"))
                .when(creditsGate).ensureCredits(any());
        assertEquals(AiModelProperties.Provider.AWD_CLOUD, factory.resolveProvider());
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.getChatModel(null));
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.getStreamingChatModel(null));
        assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getWritingModel(java.time.Duration.ofSeconds(1)));
        assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getAutomaticWritingModel(java.time.Duration.ofSeconds(1)));
        // Grok 4.3, the second reviewer here, is only on the platform's model list
        PlatformModelCatalog catalogue = mock(PlatformModelCatalog.class);
        when(catalogue.resolve(any())).thenAnswer(inv -> inv.getArgument(0));
        when(catalogue.contains(any())).thenReturn(true);
        when(platformAiChannel.availableFor(any())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        for (int reviewer : new int[]{0, 1}) assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getAutomaticWritingReviewModel(java.time.Duration.ofSeconds(1), reviewer));
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.ensurePaidAccess(1L));
        verify(platformAiChannel, never()).apiKey();
        verifyNoInteractions(usageAccountant);
    }

    @Test
    void desktopDefaultAlsoUsesAccountButExplicitLocalStaysOffline() {
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "localMode", true);
        assertEquals(AiModelProperties.Provider.AWD_CLOUD, factory.resolveTarget(null, false).channel());
        setDbProvider("OLLAMA");
        assertEquals(AiModelProperties.Provider.OLLAMA,
                factory.resolveTarget(AllowedModels.QWEN_3_7_FLASH.getModelId(), false).channel());
        factory.ensurePaidAccess(1L);
        verifyNoInteractions(creditsGate, platformAiChannel, usageAccountant);
    }

    @Test
    void mockFlagRoutesEveryChatModelToTheMockEvenInLocalMode() {
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "localMode", true);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "mockAi", true);
        setDbProvider("OPENROUTER");
        assertEquals(AiModelProperties.Provider.MOCK, factory.resolveProvider());
        assertSame(MockChatModel.INSTANCE, factory.getStreamingChatModel("anthropic/claude-sonnet-4.5"));
        assertSame(MockChatModel.INSTANCE, factory.getChatModel(null));
        assertSame(MockChatModel.INSTANCE, factory.getAuxChatModel());
        assertSame(MockChatModel.INSTANCE, factory.getChatModel(null, java.time.Duration.ofSeconds(5)));
        assertFalse(factory.usesProviderCatalog());
        assertDoesNotThrow(() -> factory.ensurePaidAccess(1L));
    }

    @Test
    void storedMockProviderIsIgnoredWithoutTheFlag() {
        setDbProvider("MOCK");
        assertNotEquals(AiModelProperties.Provider.MOCK, factory.resolveProvider());
    }

    private void setDbProvider(String provider) {
        when(systemSettingService.get(eq("ai.activeProvider"), any())).thenReturn(provider);
    }

    @Test
    @DisplayName("DB 供应商=OPENROUTER 且 modelId 为空：应走 OpenRouter 默认模型而非 Ollama")
    void openRouterProviderWithNullModelUsesOpenRouter() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA); // 静态配置故意留 OLLAMA
        setDbProvider("OPENROUTER");

        ChatLanguageModel model = factory.getChatModel(null);
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(model),
                "供应商切到 OPENROUTER 后空 modelId 不应回退本地 Ollama");

        StreamingChatLanguageModel streaming = factory.getStreamingChatModel(null);
        assertInstanceOf(OpenRouterStreamingChatModel.class, streaming);
    }

    @Test
    @DisplayName("OPENROUTER 供应商 + 非白名单 modelId：回退 OpenRouter 默认模型而非 Ollama")
    void openRouterProviderWithUnknownModelFallsBackToOpenRouterDefault() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        ChatLanguageModel model = factory.getChatModel("vendor/some-unlisted-model");
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(model));

        StreamingChatLanguageModel streaming = factory.getStreamingChatModel("vendor/some-unlisted-model");
        assertInstanceOf(OpenRouterStreamingChatModel.class, streaming);
    }

    @Test
    @DisplayName("白名单模型：无论静态供应商是什么都走 OpenRouter")
    void allowedModelAlwaysUsesOpenRouter() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA);
        ChatLanguageModel model = factory.getChatModel("deepseek/deepseek-v4-pro");
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(model),
                "白名单内的模型必须走 OpenRouter，而不是落到本地 Ollama");
        assertInstanceOf(DsmlSafeChatModel.class, model, "非流式模型要套 DSML 兜底（dev-board#2224）");
    }

    /**
     * 选了本地 Ollama 就是在明确表达「不要把内容发出去」——法律文书场景下这是产品承诺，
     * 不是偏好。而白名单短路判定排在供应商判定之前：只要 modelId 恰好在白名单里，
     * 一律被拦去 OpenRouter。更要命的是辅助模型的默认 id（qwen/qwen3.7-flash）
     * 本身就在白名单里，于是 OLLAMA 档下**每一次辅助调用都在走云端**。
     */
    @Test
    @DisplayName("供应商=OLLAMA 时，白名单模型不得把流量拽去 OpenRouter")
    void ollamaProviderKeepsAllowedModelsLocal() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA);
        setDbProvider("OLLAMA");

        ChatLanguageModel model = factory.getChatModel(AllowedModels.QWEN_3_7_FLASH.getModelId());
        assertInstanceOf(OllamaChatModel.class, DsmlSafeChatModel.unwrap(model),
                "选了本地供应商却把内容发去 OpenRouter：" + model.getClass().getName());
    }

    @Test
    @DisplayName("供应商=OLLAMA 时，辅助模型同样留在本地")
    void ollamaProviderKeepsAuxModelLocal() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA);
        setDbProvider("OLLAMA");

        assertInstanceOf(OllamaChatModel.class, DsmlSafeChatModel.unwrap(factory.getAuxChatModel()),
                "辅助调用用户根本看不见也选不了，更不该越过本地供应商");
    }

    @Test
    @DisplayName("供应商=OLLAMA（DB 未配置）：空 modelId 仍走本地 Ollama（回归保护）")
    void ollamaProviderStillUsesOllama() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA);

        assertInstanceOf(OllamaChatModel.class, DsmlSafeChatModel.unwrap(factory.getChatModel(null)));
        assertInstanceOf(OllamaStreamingChatModel.class, factory.getStreamingChatModel(null));
    }

    @Test
    @DisplayName("DB 供应商值非法时回退静态配置，不抛异常")
    void invalidDbProviderFallsBackToStaticConfig() {
        properties.setProvider(AiModelProperties.Provider.OLLAMA);
        setDbProvider("not-a-provider");

        assertInstanceOf(OllamaChatModel.class, DsmlSafeChatModel.unwrap(factory.getChatModel(null)));
    }

    @Test
    @DisplayName("DB 中 baseUrl 为空串（向导只填了 key 的场景）：应回退默认 baseUrl 而非报错")
    void blankBaseUrlInDbFallsBackToDefault() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        // 向导/后台保存时未填字段会以空串入库（toSettingsUpdates 的 safe()）
        when(systemSettingService.get(eq("external.openrouter.baseUrl"), any())).thenReturn("");
        when(systemSettingService.get(eq("external.openrouter.apiKey"), any())).thenReturn("sk-or-db-key");

        // 修复前这里抛 IllegalArgumentException: baseUrl cannot be null or empty
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(factory.getChatModel(null)));
    }

    @Test
    @DisplayName("clearCache：清空缓存后重建实例（保存新 key 后无需重启）")
    void clearCacheRebuildsModels() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        ChatLanguageModel first = factory.getChatModel("qwen/qwen3.7-flash");
        assertSame(first, factory.getChatModel("qwen/qwen3.7-flash"), "命中缓存应返回同一实例");

        factory.clearCache();
        assertNotSame(first, factory.getChatModel("qwen/qwen3.7-flash"),
                "clearCache 后应使用最新配置重建模型实例");
    }

    // 原「白名单必须包含前端硬编码的 8 个 id」断言已删除：前端不再硬编码模型清单
    // （改由 GET /api/ai/models 下发），那 8 个 id 里多数也已随本次白名单换代删掉，
    // 留着只会在每次换代时报假警。替代护栏在模型目录端点的测试里：
    // 它断言端点下发的清单等于 AllowedModels.availableIn(当前区域)，方向是双向的。

    // ==================== 生效模型解析与视觉能力 ====================
    //
    // 这组的意义：请求里带的 modelId **不等于**实际发出去的模型（三条静默改写路径）。
    // 视觉判定必须建立在「真正生效的那个 id」上，否则会把 image 内容块发给读不了图的模型。

    @Test
    @DisplayName("resolveEffectiveModelId：白名单模型原样生效")
    void effectiveModelKeepsWhitelistedId() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        assertEquals("moonshotai/kimi-k3", factory.resolveEffectiveModelId("moonshotai/kimi-k3"));
    }

    @Test
    @DisplayName("resolveEffectiveModelId：非白名单被回落成默认模型——这正是不能按请求 id 判能力的原因")
    void effectiveModelReflectsSilentFallback() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");

        assertEquals("deepseek/deepseek-v4-flash", factory.resolveEffectiveModelId("some/unknown-vision-model"));
        // 请求里那个名字听着像视觉模型，实际发出去的是纯文本的默认模型
        assertFalse(factory.effectiveModelSupportsVision("some/unknown-vision-model"),
                "按请求 id 判会判成支持视觉，按生效 id 判才是对的");
    }

    @Test
    @DisplayName("effectiveModelSupportsVision：显式本地档恒 false——Ollama 走另一套图片编组，本次不接")
    void localProviderNeverReportsVision() {
        when(systemSettingService.get(eq("ai.activeProvider"), any())).thenReturn("OLLAMA");
        // 请求的是支持视觉的云端模型，但显式本地档会忽略它、改用本机模型
        assertFalse(factory.effectiveModelSupportsVision("moonshotai/kimi-k3"));
        assertEquals(properties.getOllama().getModelName(),
                factory.resolveEffectiveModelId("moonshotai/kimi-k3"));
    }

    @Test
    @DisplayName("effectiveModelSupportsVision：白名单里的视觉/非视觉模型各自如实回答")
    void visionCapabilityMatchesCatalog() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        assertTrue(factory.effectiveModelSupportsVision("moonshotai/kimi-k3"));
        assertFalse(factory.effectiveModelSupportsVision("deepseek/deepseek-v4-flash"));
    }

    @Test
    @DisplayName("resolveTarget 与 getStreamingChatModel 落到同一个通道——两份解析漂移会让同步路和流式路发给不同模型")
    void resolveTargetAgreesWithStreamingDispatch() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        assertEquals(AiModelProperties.Provider.OPENROUTER,
                factory.resolveTarget("moonshotai/kimi-k3", false).channel());
        assertInstanceOf(OpenRouterStreamingChatModel.class, factory.getStreamingChatModel("moonshotai/kimi-k3"));

        when(systemSettingService.get(eq("ai.activeProvider"), any())).thenReturn("OLLAMA");
        factory.clearCache();
        assertEquals(AiModelProperties.Provider.OLLAMA,
                factory.resolveTarget("moonshotai/kimi-k3", false).channel());
        assertInstanceOf(OllamaStreamingChatModel.class, factory.getStreamingChatModel("moonshotai/kimi-k3"));
    }

    // ==================== 默认模型与辅助模型（本次改造新增） ====================

    @Test
    @DisplayName("resolveDefaultModel：DB 未配置时回退 yml 的 open-router.default-model")
    void resolveDefaultModelFallsBackToYml() {
        assertEquals(properties.getOpenRouter().getDefaultModel(), factory.resolveDefaultModel());
    }

    @Test
    @DisplayName("resolveDefaultModel：DB 的 ai.defaultModel 优先；空白值视为未配置")
    void resolveDefaultModelPrefersDbSetting() {
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("z-ai/glm-5.2");
        assertEquals("z-ai/glm-5.2", factory.resolveDefaultModel());

        // 向导/后台未填的字段会以空串入库，必须回退而不是把默认模型置空
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("  ");
        assertEquals(properties.getOpenRouter().getDefaultModel(), factory.resolveDefaultModel());
    }

    @Test
    @DisplayName("非白名单 modelId 的回落要用 ai.defaultModel，而不是钉死在 yml 上")
    void unknownModelFallsBackToConfiguredDefaultModel() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("z-ai/glm-5.2");

        // 缓存键含模型 ID：回落命中的实例应与直接请求 glm-5.2 是同一个
        assertSame(factory.getChatModel("z-ai/glm-5.2"),
                factory.getChatModel("vendor/some-unlisted-model"),
                "回落目标应是管理员设置的默认模型");
        assertSame(factory.getStreamingChatModel("z-ai/glm-5.2"),
                factory.getStreamingChatModel("vendor/some-unlisted-model"));
    }

    @Test
    @DisplayName("getAuxChatModel：默认取 yml 的 ai.aux-model（白名单里最便宜的一条）")
    void auxModelDefaultsToConfiguredCheapModel() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        ChatLanguageModel aux = factory.getAuxChatModel();
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(aux));
        assertSame(factory.getChatModel("qwen/qwen3.7-flash"), aux,
                "辅助调用必须落在 ai.aux-model 上，落到默认模型就等于没省钱");
    }

    @Test
    @DisplayName("getAuxChatModel：DB 的 ai.auxModel 优先")
    void auxModelPrefersDbSetting() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("deepseek/deepseek-v4-flash");

        assertSame(factory.getChatModel("deepseek/deepseek-v4-flash"), factory.getAuxChatModel());
    }

    @Test
    @DisplayName("getAuxChatModel：非白名单一律报错，不静默回落默认模型（账单要到月底才看得出来）")
    void auxModelRejectsNonAllowlistedId() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("vendor/ghost-model");

        var e = assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> factory.getAuxChatModel());
        assertEquals("ai-aux-model", e.getFeature());
        assertTrue(e.getMessage().contains("vendor/ghost-model"), e.getMessage());
        for (String forbidden : new String[]{"登录", "未授权", "请先"}) {
            assertFalse(e.getMessage().contains(forbidden),
                    "业务错误文案不得含「" + forbidden + "」：前端据此判定掉线并清会话");
        }
    }

    @Test
    @DisplayName("getAuxChatModel：平台通道下辅助调用仍走平台密钥（否则省钱省在用户自己的 key 上）")
    void auxModelStaysOnPlatformChannel() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-provisioned");
        when(platformAiChannel.keyFingerprint()).thenReturn("abc123");

        // intl platform: every request carries the intl provider policy, so it goes through the routed transport
        assertInstanceOf(StreamBackedChatModel.class, DsmlSafeChatModel.unwrap(factory.getAuxChatModel()));
        verify(platformAiChannel, atLeastOnce()).apiKey();
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    // ==================== GEMINI 档下线的存量迁移 ====================

    @Test
    @DisplayName("启动期迁移：DB 里存量的 GEMINI 改写成 OLLAMA，不静默回退 yml 静态配置")
    void migratesRetiredGeminiProvider() {
        setDbProvider("gemini");

        factory.migrateRetiredGeminiProvider();
        verify(systemSettingService).set("ai.activeProvider", "OLLAMA");
    }

    @Test
    @DisplayName("启动期迁移是幂等的：值不是 GEMINI 就一个字都不写")
    void migrationIsIdempotent() {
        setDbProvider("OPENROUTER");

        factory.migrateRetiredGeminiProvider();
        factory.migrateRetiredGeminiProvider();
        verify(systemSettingService, never()).set(eq("ai.activeProvider"), anyString());
    }

    // ==================== 思考强度（dev-board#1061） ====================

    @Test
    @DisplayName("思考强度只接到名单内模型：BYOK 与平台两条流式构建口径都带上，名单外不带")
    void reasoningEffortIsWiredOnlyForListedModels() {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        OpenRouterStreamingChatModel k3 = (OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3");
        assertEquals("medium", k3.reasoningEffort());
        OpenRouterStreamingChatModel ds = (OpenRouterStreamingChatModel) factory.getStreamingChatModel("deepseek/deepseek-v4-flash");
        assertNull(ds.reasoningEffort(), "名单外模型的请求体不许多出 reasoning 字段");

        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-provisioned");
        when(platformAiChannel.keyFingerprint()).thenReturn("abc123");
        factory.clearCache();
        OpenRouterStreamingChatModel platformK3 =
                (OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3");
        assertEquals("medium", platformK3.reasoningEffort(), "平台通道同样要带上");
    }

    @Test
    @DisplayName("供应商路由只接到思考型模型名单：开关关掉或名单外都不带")
    void providerRoutingIsWiredOnlyForListedModelsWhenEnabled() {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setEnabled(true);
        routing.setQuantizations(java.util.List.of("fp8", "unknown"));
        factory.setProviderRoutingForTest(routing, 30);
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        OpenRouterStreamingChatModel.ProviderRouting k3 =
                ((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).providerRouting();
        assertEquals(new OpenRouterStreamingChatModel.ProviderRouting("latency", java.util.List.of("fp8", "unknown"), true, 30), k3);
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("qwen/qwen3.7-flash")).providerRouting(),
                "单供应商模型不许带量化硬过滤");

        routing.setEnabled(false);
        factory.clearCache();
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).providerRouting());
    }

    @Test
    @DisplayName("零留存（zdr-models）：默认关；列入的模型逐个带 zdr，与路由开关和思考型名单无关；非自动写作也带")
    void zdrIsPerModelOffByDefaultAndIndependentOfTheReasoningList() {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3"));
        factory.setReasoningPropertiesForTest(reasoning);
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setEnabled(true);
        factory.setProviderRoutingForTest(routing, 30);
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        String flash = "deepseek/deepseek-v4-flash";

        assertTrue(routing.getZdrModels().isEmpty(), "默认关");
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel(flash)).providerRouting());
        assertEquals(new OpenRouterStreamingChatModel.ProviderRouting("latency", java.util.List.of(), true, 30, false),
                ((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).providerRouting());

        routing.setZdrModels(java.util.List.of(" DeepSeek/DeepSeek-V4-Flash ", "moonshotai/kimi-k3"));
        factory.clearCache();
        OpenRouterStreamingChatModel.ProviderRouting flashRoute =
                ((OpenRouterStreamingChatModel) factory.getStreamingChatModel(flash)).providerRouting();
        assertEquals(new OpenRouterStreamingChatModel.ProviderRouting(null, java.util.List.of(), true, 0, true), flashRoute,
                "名单外模型只带 zdr：不排序、不过滤量化、不开首字节换家");
        assertEquals(new OpenRouterStreamingChatModel.ProviderRouting("latency", java.util.List.of(), true, 30, true),
                ((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).providerRouting());
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("qwen/qwen3.7-flash")).providerRouting(),
                "没列入的模型不带（没有 ZDR 端点的模型带了会整条报错）");

        routing.setEnabled(false);
        factory.clearCache();
        assertEquals(flashRoute, ((OpenRouterStreamingChatModel) factory.getStreamingChatModel(flash)).providerRouting(),
                "路由开关只管排序/量化，不管零留存");
        assertTrue(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).providerRouting().zdr());

        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(flash);
        assertEquals(flashRoute, openRouter(factory.getWritingModel(java.time.Duration.ofSeconds(2))).providerRouting(),
                "非自动写作不带排序偏好，但零留存照带");
    }

    @Test
    @DisplayName("发版配置（application.yml）：11 个模型强制零留存；两个 kimi 只优先 Wafer、无硬过滤；其余目录模型请求体不变")
    void shippedConfigForcesZdrOnElevenModelsAndOnlyPrefersWaferForTheTwoKimi() throws Exception {
        var sources = new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("application", new org.springframework.core.io.ClassPathResource("application.yml"));
        var binder = new org.springframework.boot.context.properties.bind.Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(sources.get(0)));
        com.checkba.config.AiProviderRoutingProperties routing = binder.bind("ai.provider-routing",
                com.checkba.config.AiProviderRoutingProperties.class).get();
        com.checkba.config.AiReasoningProperties reasoning = binder.bind("ai.reasoning",
                com.checkba.config.AiReasoningProperties.class).get();
        factory.setReasoningPropertiesForTest(reasoning);
        factory.setProviderRoutingForTest(routing, 30);

        java.util.Set<String> forced = java.util.Set.of("anthropic/claude-haiku-4.5", "anthropic/claude-sonnet-5.5", "anthropic/claude-opus-5.5",
                "anthropic/claude-sonnet-5", "openai/gpt-5.6-terra", "google/gemini-3.6-flash", "x-ai/grok-4.5",
                "deepseek/deepseek-v4-flash", "minimax/minimax-m3", "moonshotai/kimi-k2.6", "z-ai/glm-5.2");
        java.util.Set<String> preferred = java.util.Set.of("moonshotai/kimi-k3", "moonshotai/kimi-k3.1-pro");
        assertEquals(forced, new java.util.HashSet<>(routing.getZdrModels()), "强制零留存名单就是这 11 个");
        assertEquals("deepseek/deepseek-v4-flash", routing.getZdrHelperModel(), "dev-board#2280 零留存辅助模型");
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(routing).isEmpty(), "随包配置启动检查无问题");

        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (AllowedModels m : AllowedModels.values()) {
            String id = m.getModelId();
            OpenRouterStreamingChatModel.ProviderRouting r = factory.providerRoutingFor(id);
            var provider = r == null ? json.createObjectNode()
                    : json.readTree(OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}", r)).path("provider");
            if (forced.contains(id)) {
                assertTrue(provider.path("zdr").asBoolean(), id + " 必须强制零留存");
                assertFalse(provider.has("order"), id);
            } else if (preferred.contains(id)) {
                assertFalse(provider.has("zdr"), id + " 不能带零留存硬过滤（Wafer 挂了要能换家）");
                assertFalse(provider.has("data_collection"), id);
                assertEquals("[\"wafer\"]", provider.path("order").toString(), id + " 先试 Wafer");
                assertTrue(provider.path("allow_fallbacks").asBoolean(), id + " 首选不可用时照常换家");
            } else {
                assertFalse(provider.has("zdr") || provider.has("order"), id + " 不在名单里，请求体不带隐私路由");
            }
        }
        assertEquals("latency", factory.providerRoutingFor("moonshotai/kimi-k3").sort(), "思考型路由照旧，与优先供应商叠加");
    }

    @Test
    @DisplayName("后台非流式调用：名单内模型改走自有传输并带隐私路由；名单外、awdai_ 网关、百炼照旧 OpenAiChatModel")
    void backgroundCallsCarryPrivacyRoutingOnlyForListedModelsOnOpenRouterKeys() throws Exception {
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setZdrModels(java.util.List.of("deepseek/deepseek-v4-flash"));
        routing.setPreferredProviders(java.util.Map.of("moonshotai/kimi-k3.1-pro", java.util.List.of("wafer")));
        factory.setProviderRoutingForTest(routing, 30);
        setDbProvider("OPENROUTER");
        String flash = "deepseek/deepseek-v4-flash";
        java.util.function.Function<ChatLanguageModel, OpenRouterStreamingChatModel.ProviderRouting> routeOf = model -> {
            ChatLanguageModel inner = DsmlSafeChatModel.unwrap(model);
            assertInstanceOf(DsmlSafeChatModel.class, model, "DSML 兜底照套");
            assertInstanceOf(StreamBackedChatModel.class, inner);
            return ((StreamBackedChatModel) inner).delegate().providerRouting();
        };

        var zdrOnly = OpenRouterStreamingChatModel.ProviderRouting.zdrOnly();
        assertEquals(zdrOnly, routeOf.apply(factory.getChatModel(flash)), "缓存的辅助模型");
        assertEquals(zdrOnly, routeOf.apply(factory.getChatModel(flash, java.time.Duration.ofSeconds(3))), "有限时的辅助调用");
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(flash);
        assertEquals(zdrOnly, routeOf.apply(factory.getAuxChatModel()), "起标题/摘要/记忆走的辅助模型");
        assertEquals(new OpenRouterStreamingChatModel.ProviderRouting(null, java.util.List.of(), true, 0, false,
                java.util.List.of("wafer")), routeOf.apply(factory.getChatModel("moonshotai/kimi-k3.1-pro")),
                "kimi 只优先、不强制");
        assertInstanceOf(OpenAiChatModel.class, DsmlSafeChatModel.unwrap(factory.getChatModel("qwen/qwen3.7-flash")),
                "名单外模型照旧");

        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-intl-runtime");
        factory.clearCache();
        assertEquals(OpenRouterStreamingChatModel.ProviderRouting.intl(zdrOnly, java.util.List.of("DeepInfra", "Azure"),
                        java.util.List.of("DeepSeek", "Moonshot AI", "Alibaba", "Baidu", "SiliconFlow", "StreamLake")),
                PlatformAiUserScope.call(72L, () -> routeOf.apply(factory.getChatModel(flash))),
                "国际平台通道（OpenRouter 运行时 key）带完整国际站策略");
        when(platformAiChannel.apiKey()).thenReturn("awdai_account-a");
        when(platformAiChannel.isBailian()).thenReturn(true);
        factory.clearCache();
        assertInstanceOf(GatewayBlockingChatModel.class, DsmlSafeChatModel.unwrap(
                PlatformAiUserScope.call(72L, () -> factory.getChatModel(flash))), "网站网关使用无重试无连接复用的专用阻塞客户端");
        assertTrue(ChatModelFactory.isWebsiteGateway(
                PlatformAiUserScope.call(72L, () -> factory.getChatModel(flash))), "连接级网关标识随模型携带");
    }

    @Test
    @DisplayName("dev-board#2319：自备密钥的不限时后台调用断线可重试（共 3 次）；限时调用与平台通道只发一次")
    void onlyUnboundedByokBackgroundCallsRetry() {
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        String flash = "deepseek/deepseek-v4-flash";
        routing.setZdrModels(java.util.List.of(flash));
        factory.setProviderRoutingForTest(routing, 30);
        setDbProvider("OPENROUTER");
        java.util.function.ToIntFunction<ChatLanguageModel> attemptsOf = model ->
                ((StreamBackedChatModel) DsmlSafeChatModel.unwrap(model)).maxAttempts();

        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(flash);
        assertEquals(3, attemptsOf.applyAsInt(factory.getAuxChatModel()), "标题/摘要/标签/解析抽取");
        assertEquals(1, attemptsOf.applyAsInt(factory.getChatModel(flash, java.time.Duration.ofSeconds(3))),
                "限时调用由调用方按预算重试");

        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-intl-runtime");
        factory.clearCache();
        assertEquals(1, attemptsOf.applyAsInt(PlatformAiUserScope.call(72L, () -> factory.getChatModel(flash))),
                "平台通道不重放扣费不明的请求");
    }

    @Test
    @DisplayName("dev-board#2295：零留存辅助模型的后台调用关思考（effort=none）；其他模型、对话流式请求不带")
    void zdrHelperBackgroundCallsTurnReasoningOff() {
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        String flash = "deepseek/deepseek-v4-flash";
        String haiku = "anthropic/claude-haiku-4.5";
        routing.setZdrModels(java.util.List.of(flash, haiku));
        routing.setZdrHelperModel(flash);
        factory.setProviderRoutingForTest(routing, 30);
        setDbProvider("OPENROUTER");
        java.util.function.Function<ChatLanguageModel, String> effortOf = model ->
                ((StreamBackedChatModel) DsmlSafeChatModel.unwrap(model)).delegate().reasoningEffort();

        assertEquals("none", effortOf.apply(factory.getChatModel(flash)), "缓存的辅助模型");
        assertEquals("none", effortOf.apply(factory.getChatModel(flash, java.time.Duration.ofSeconds(3), 700)), "有输出上限的辅助调用");
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(flash);
        assertEquals("none", effortOf.apply(factory.getAuxChatModel()), "起标题/摘要/记忆走的辅助模型");
        assertNull(effortOf.apply(factory.getChatModel(haiku)), "其他零留存模型不动");
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel(flash)).reasoningEffort(),
                "对话/子 Agent 的流式请求不关思考");
    }

    @Test
    @DisplayName("思考强度名单为空或未注入配置：一个模型都不带")
    void reasoningEffortAbsentWithoutConfiguration() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).reasoningEffort());
        factory.setReasoningPropertiesForTest(new com.checkba.config.AiReasoningProperties());
        factory.clearCache();
        assertNull(((OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3")).reasoningEffort());
    }

    @Test
    @DisplayName("智能路由按轮思考强度覆盖：名单内模型按 override 分别缓存实例，名单外模型仍为 null")
    void reasoningEffortOverrideRespectsAllowlistAndSeparatesCacheEntries() {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(java.util.List.of("moonshotai/kimi-k3", "deepseek/deepseek-v4-pro"));
        factory.setReasoningPropertiesForTest(reasoning);
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);

        OpenRouterStreamingChatModel defaultK3 =
                (OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3");
        OpenRouterStreamingChatModel highK3 =
                (OpenRouterStreamingChatModel) factory.getStreamingChatModel("moonshotai/kimi-k3", "high");
        assertEquals("medium", defaultK3.reasoningEffort());
        assertEquals("high", highK3.reasoningEffort());

        OpenRouterStreamingChatModel unlistedFlash =
                (OpenRouterStreamingChatModel) factory.getStreamingChatModel("deepseek/deepseek-v4-flash", "low");
        assertNull(unlistedFlash.reasoningEffort(), "名单外模型即便传入 override 也不带 reasoning 字段");

        ChatModelFactory.ResolvedTarget autoTarget = factory.resolveTarget("auto", false);
        assertEquals(AiModelProperties.Provider.OPENROUTER, autoTarget.channel());
        assertEquals(factory.resolveDefaultModel(), autoTarget.modelId());
    }

    // ==================== 平台通道「AI WorkDeck 云端」（PR-B） ====================

    @Test
    @DisplayName("AWD_CLOUD：即便是白名单模型也走平台密钥，不能落到 BYOK 的 OpenRouter key")
    void platformChannelTakesPrecedenceOverAllowlistShortcut() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-provisioned");
        when(platformAiChannel.keyFingerprint()).thenReturn("abc123");

        assertInstanceOf(StreamBackedChatModel.class, DsmlSafeChatModel.unwrap(factory.getChatModel("anthropic/claude-sonnet-5")));
        assertInstanceOf(OpenRouterStreamingChatModel.class, factory.getStreamingChatModel("anthropic/claude-sonnet-5"));
        // the intl account is open-weight only: a closed-weight pick goes out as the intl default
        assertEquals("deepseek/deepseek-v4-pro",
                ((OpenRouterStreamingChatModel) factory.getStreamingChatModel("anthropic/claude-sonnet-5")).modelName());
        // 白名单短路分支绝不能先命中——那条路用的是 BYOK 的 key
        verify(platformAiChannel, atLeastOnce()).apiKey();
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    @Test
    @DisplayName("AWD_CLOUD 但未连接账户：明确报错，不静默回退 BYOK 花用户自己的 key")
    void platformChannelWithoutAccountFailsLoudly() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.NOT_CONNECTED,
                "「AI WorkDeck 云端」需要连接账户，请到设置页粘贴账户 Key"));

        var e = assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getChatModel("deepseek/deepseek-v4-flash"));
        assertEquals(com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, e.getKind());
        assertTrue(e.getMessage().contains("连接账户"), e.getMessage());
        // 绝不回落 BYOK：用户自己的 key 一次都不该被读到
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    @Test
    @DisplayName("故障转移换模型不换通道：平台通道下备选模型仍走平台密钥，不碰 BYOK 的 key")
    void failoverCandidateStaysOnPlatformChannel() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-provisioned");
        when(platformAiChannel.keyFingerprint()).thenReturn("abc123");

        // 编排器故障转移就是拿备选 modelId 再调一次工厂——通道由 provider 决定，与 modelId 无关
        assertInstanceOf(OpenRouterStreamingChatModel.class,
                factory.getStreamingChatModel("qwen/qwen3.7-flash"));
        verify(platformAiChannel, atLeastOnce()).apiKey();
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    @Test
    @DisplayName("平台通道用之前先建用量基线：否则重启后第一条消息永远显示「待结算」")
    void platformChannelEstablishesUsageBaselineBeforeCall() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenReturn("sk-or-provisioned");
        when(platformAiChannel.keyFingerprint()).thenReturn("abc123");

        factory.getStreamingChatModel("anthropic/claude-sonnet-5");
        verify(usageAccountant, atLeastOnce()).ensureBaselineAsync(any());
    }

    @Test
    @DisplayName("断开账户：activeProvider 从平台通道切到还配着 key 的 OpenRouter")
    void demoteFallsBackToConfiguredOpenRouter() {
        setDbProvider("AWD_CLOUD");
        when(systemSettingService.get(eq("external.openrouter.apiKey"), any())).thenReturn("sk-or-db-key");

        assertEquals("OPENROUTER", factory.demotePlatformProvider());
        verify(systemSettingService).set("ai.activeProvider", "OPENROUTER");
    }

    @Test
    @DisplayName("断开账户且没有任何云端 key：落到本地 Ollama（而不是留在打不通的平台通道）")
    void demoteFallsBackToOllamaWhenNothingConfigured() {
        properties.getOpenRouter().setApiKey("");
        setDbProvider("AWD_CLOUD");

        assertEquals("OLLAMA", factory.demotePlatformProvider());
        verify(systemSettingService).set("ai.activeProvider", "OLLAMA");
    }

    @Test
    @DisplayName("当前供应商不是平台通道：断开账户不动用户的选择")
    void demoteLeavesOtherProvidersAlone() {
        setDbProvider("OPENROUTER");

        assertNull(factory.demotePlatformProvider());
        verify(systemSettingService, never()).set(eq("ai.activeProvider"), anyString());
    }

    @Test
    @DisplayName("多租户：还有按用户的密钥在用时，断开机器级账户不降级（否则把租户一起打断）")
    void demoteKeepsPlatformWhenPerUserKeysExist() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.hasPerUserKeys()).thenReturn(true);
        when(systemSettingService.get(eq("external.openrouter.apiKey"), any())).thenReturn("sk-or-db-key");

        assertNull(factory.demotePlatformProvider());
        verify(systemSettingService, never()).set(eq("ai.activeProvider"), anyString());
    }

    // ==================== per-user 平台密钥（server 模式多租户） ====================

    @Test
    @DisplayName("按用户取密钥：身份来自作用域，两个用户拿到不同的模型实例")
    void perUserScopeYieldsSeparateModelInstances() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenAnswer(inv ->
                PlatformAiUserScope.current() == 1L ? "sk-or-alice" : "sk-or-bob");
        when(platformAiChannel.keyFingerprint()).thenAnswer(inv ->
                PlatformAiUserScope.current() == 1L ? "aaaaaa" : "bbbbbb");

        ChatLanguageModel alice = PlatformAiUserScope.call(1L, () -> factory.getChatModel("anthropic/claude-sonnet-5"));
        ChatLanguageModel bob = PlatformAiUserScope.call(2L, () -> factory.getChatModel("anthropic/claude-sonnet-5"));

        assertNotSame(alice, bob, "不同用户的密钥指纹不同，模型实例必须分叉，绝不能串用额度");
        assertSame(alice, PlatformAiUserScope.call(1L, () -> factory.getChatModel("anthropic/claude-sonnet-5")));
    }

    @Test
    @DisplayName("多租户下缺身份：报业务错误，绝不回落 BYOK 或机器级密钥")
    void missingScopeFailsLoudly() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.CONFLICT,
                "本次 AI 调用未携带用户身份，「AI WorkDeck 云端」无法确定额度归属"));

        var e = assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getChatModel("anthropic/claude-sonnet-5"));
        assertEquals(com.checkba.service.account.AccountException.Kind.CONFLICT, e.getKind());
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
        for (String forbidden : new String[]{"登录", "未授权", "请先"}) {
            assertFalse(e.getMessage().contains(forbidden),
                    "业务错误文案不得含「" + forbidden + "」：前端据此判定掉线并清会话");
        }
    }
    @Test
    @DisplayName("限时辅助模型不会复用长超时缓存，HTTP失败不自动重发")
    void boundedAuxiliaryModelDoesNotRetry() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            byte[] body = "{\"error\":{\"message\":\"unavailable\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            properties.setProvider(AiModelProperties.Provider.OPENROUTER);
            properties.getOpenRouter().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            ChatLanguageModel bounded = factory.getAuxChatModel(java.time.Duration.ofSeconds(2));
            assertNotSame(factory.getAuxChatModel(), bounded);
            assertThrows(RuntimeException.class, () -> bounded.generate("test"));
            assertEquals(1, calls.get(), "503 不可触发模型内部的自动重试");
        } finally { server.stop(0); }
    }

    @Test
    void explicitPlatformModelUsesTheCallingUsersKeyEvenWhenServerDefaultsToByok() throws Exception {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn("deepseek/deepseek-v4-flash");
        when(systemSettingService.get(eq("external.openrouter.apiKey"), any())).thenReturn("synthetic-machine-key");
        when(platformAiChannel.apiKey()).thenAnswer(invocation -> {
            assertEquals(72L, PlatformAiUserScope.current()); return "synthetic-user-72-key";
        });
        var authorization = new java.util.concurrent.atomic.AtomicReference<String>();
        var body = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] reply = ("{\"id\":\"synthetic\",\"object\":\"chat.completion\",\"created\":1,"
                    + "\"model\":\"deepseek/deepseek-v4-flash\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"synthetic reply\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length); exchange.getResponseBody().write(reply); exchange.close();
        });
        server.start();
        try {
            properties.getOpenRouter().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var target = PlatformAiUserScope.call(72L, () -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(2), 1800));
            assertEquals("deepseek/deepseek-v4-flash", target.modelId());
            assertEquals("synthetic reply", target.model().generate(dev.langchain4j.data.message.UserMessage.from("synthetic prompt")).content().text());
            assertEquals("Bearer synthetic-user-72-key", authorization.get());
            assertTrue(body.get().contains(target.modelId()));
            assertEquals(AiModelProperties.Provider.OPENROUTER, factory.resolveProvider());
            verify(creditsGate).ensureCredits(72L); verify(usageAccountant).ensureBaselineAsync(72L);
            verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
            verify(systemSettingService, never()).set(anyString(), anyString());
        } finally { server.stop(0); }
    }

    @Test
    void explicitDomesticPlatformUsesCatalogueEvenWhenDefaultIsByokAndDoesNotRetry() throws Exception {
        setDbProvider("OPENROUTER");
        when(platformAiChannel.availableFor(72L)).thenReturn(true);
        when(platformAiChannel.isBailian()).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("awdai_synthetic-user-72");
        var catalogue = mock(PlatformModelCatalog.class);
        when(catalogue.resolve(anyString())).thenReturn("qwen3.8-flash");
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var authorization = new java.util.concurrent.atomic.AtomicReference<String>();
        var request = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/account/ai/v1/chat/completions", exchange -> {
            calls.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] body = "{\"error\":{\"message\":\"unavailable\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            properties.getOpenRouter().setBaseUrl("http://127.0.0.1:1/forbidden-openrouter");
            when(platformAiChannel.baseUrl(anyString())).thenReturn(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai/v1");
            var target = PlatformAiUserScope.call(72L, () -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(2), 1800));
            assertEquals("qwen3.8-flash", target.modelId());
            assertThrows(RuntimeException.class, () -> target.model().generate("synthetic prompt"));
            assertEquals(1, calls.get());
            assertEquals("Bearer awdai_synthetic-user-72", authorization.get());
            assertTrue(request.get().contains("qwen3.8-flash"));
            assertFalse(request.get().contains("synthetic-machine-key"));
            assertEquals(AiModelProperties.Provider.OPENROUTER, factory.resolveProvider());
            verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
        } finally { server.stop(0); }
    }

    @Test
    void domesticExplicitTextModelDoesNotSilentlyBecomeToolModelAndReviewersDiffer() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.availableFor(any())).thenReturn(true);
        when(platformAiChannel.isBailian()).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("awdai_synthetic");
        when(platformAiChannel.baseUrl(anyString())).thenReturn("https://www.aiworkdeck.com/api/account/ai/v1");
        var catalogue = mock(PlatformModelCatalog.class);
        when(catalogue.resolve(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(catalogue.model("text-model")).thenReturn(new PlatformModelCatalog.Model(
                "text-model", "Text", "Provider", 1000, 100, false, false, 1, 2, false));
        when(catalogue.contains("qwen3.8-max")).thenReturn(true);
        when(catalogue.contains("qwen3.8-flash")).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        assertEquals("text-model", factory.resolveEffectiveModelId("text-model"));
        assertFalse(factory.effectiveModelSupportsTools("text-model"));
        assertEquals(850, factory.platformContextBudget("text-model", 100000, .85));
        assertEquals(500, factory.platformContextBudget("text-model", 500, .85));
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.platformContextBudget("unknown", 100000, .85));
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.ensureToolCapableModel("text-model"));
        var timeout = java.time.Duration.ofSeconds(2);
        assertEquals("qwen3.8-max", factory.getAutomaticWritingReviewModel(timeout, 0).modelName());
        assertEquals("qwen3.8-flash", factory.getAutomaticWritingReviewModel(timeout, 1).modelName());
    }

    @Test
    void oldDomesticSavedSelectionCanStillBeSavedWithoutAcceptingUnknownModels() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.isBailian()).thenReturn(true);
        var catalogue = mock(PlatformModelCatalog.class);
        when(catalogue.resolve("qwen/qwen3.8-max")).thenReturn("qwen3.8-flash");
        when(catalogue.model("qwen3.8-flash")).thenReturn(new PlatformModelCatalog.Model(
                "qwen3.8-flash", "Flash", "Alibaba", 1000, 100, true, true, 1, 2, false));
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        assertTrue(factory.isAvailableModel("qwen/qwen3.8-max"));
        assertFalse(factory.isAvailableModel("unavailable/new-model"));
    }

    @Test
    void explicitPlatformModelRejectsMissingIdentityAndMachineKeyFallback() {
        setDbProvider("OPENROUTER");
        assertThrows(com.checkba.service.account.AccountException.class,
                () -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(1), 100));
        when(platformAiChannel.usesMachineKey(72L)).thenReturn(true);
        assertThrows(com.checkba.service.account.AccountException.class,
                () -> PlatformAiUserScope.call(72L, () -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(1), 100)));
        verify(platformAiChannel, never()).apiKey(); verifyNoInteractions(creditsGate, usageAccountant);
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    @Test
    void explicitPlatformCreditsFailureCannotFallbackToTheServerKey() {
        setDbProvider("OPENROUTER");
        doThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.CONFLICT, "synthetic no credits"))
                .when(creditsGate).ensureCredits(72L);
        assertThrows(com.checkba.service.account.AccountException.class,
                () -> PlatformAiUserScope.call(72L, () -> factory.getPlatformChatModel(java.time.Duration.ofSeconds(1), 100)));
        verify(platformAiChannel, never()).apiKey(); verifyNoInteractions(usageAccountant);
        verify(systemSettingService, never()).get(eq("external.openrouter.apiKey"), any());
    }

    @Test
    @DisplayName("限时辅助调用终止本地慢HTTP等待")
    void boundedAuxiliaryModelTimesOutHttp() throws Exception {
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/", exchange -> {
            entered.countDown();
            try { release.await(3, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            properties.setProvider(AiModelProperties.Provider.OPENROUTER);
            properties.getOpenRouter().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            ChatLanguageModel bounded = factory.getAuxChatModel(java.time.Duration.ofMillis(200));
            long start = System.nanoTime();
            assertThrows(RuntimeException.class, () -> bounded.generate("test"));
            assertEquals(0, entered.getCount());
            assertTrue(java.time.Duration.ofNanos(System.nanoTime() - start).toMillis() < 2000);
        } finally { release.countDown(); server.stop(0); executor.shutdownNow(); }
    }

    @Test
    void decisionsFrozenAsLocalNeverResolveCloudCredentialsAfterSettingsChange() {
        setDbProvider("OPENROUTER");
        clearInvocations(systemSettingService);
        assertNull(factory.decisionCredentials("deepseek/deepseek-v4-flash", AiModelProperties.Provider.OLLAMA));
        verifyNoInteractions(systemSettingService, platformAiChannel, creditsGate, usageAccountant);
    }

    @Test
    void decisionChannelChangeFallsBackBeforeResolvingAnyKey() {
        setDbProvider("AWD_CLOUD");
        assertNull(factory.decisionCredentials("deepseek/deepseek-v4-flash", AiModelProperties.Provider.OPENROUTER));
        verifyNoInteractions(platformAiChannel, creditsGate, usageAccountant);
        verify(systemSettingService, never()).get(eq(ChatModelFactory.SETTING_OPENROUTER_API_KEY), any());
        setDbProvider("OLLAMA");
        assertNull(factory.decisionCredentials("deepseek/deepseek-v4-flash", AiModelProperties.Provider.AWD_CLOUD));
        verifyNoInteractions(platformAiChannel, creditsGate, usageAccountant);
    }

    @Test
    void decisionByokUsesOwnSettingsAndNeverPlatformProvisioning() {
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq(ChatModelFactory.SETTING_OPENROUTER_API_KEY), any()))
                .thenReturn("synthetic-byok");
        when(systemSettingService.get(eq(ChatModelFactory.SETTING_OPENROUTER_BASE_URL), any()))
                .thenReturn("https://example.test/relay/api/v1");
        var credentials = factory.decisionCredentials("deepseek/deepseek-v4-flash", AiModelProperties.Provider.OPENROUTER);
        assertEquals("synthetic-byok", credentials.apiKey());
        assertEquals("https://example.test/relay/api/v1", credentials.baseUrl());
        assertFalse(credentials.platform());
        assertFalse(credentials.toString().contains("synthetic-byok"));
        verifyNoInteractions(platformAiChannel, creditsGate, usageAccountant);
    }

    @Test
    void decisionPlatformPreservesUserScopeAndDoesNotBorrowByokKey() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.apiKey()).thenAnswer(invocation -> {
            assertEquals(9L, PlatformAiUserScope.current());
            return "synthetic-platform";
        });
        var credentials = PlatformAiUserScope.call(9L, () -> factory.decisionCredentials(
                "deepseek/deepseek-v4-flash", AiModelProperties.Provider.AWD_CLOUD));
        assertTrue(credentials.platform());
        assertEquals("synthetic-platform", credentials.apiKey());
        assertNull(PlatformAiUserScope.current());
        verify(creditsGate).ensureCredits(9L);
        verify(usageAccountant).ensureBaselineAsync(9L);
        verify(systemSettingService, never()).get(eq(ChatModelFactory.SETTING_OPENROUTER_API_KEY), any());
    }

    /**
     * 2026-09-16 国际站云后端事故：system_setting 里没有 ai.activeProvider，静态默认值
     * open-router 生效，而云后端本就不该配 BYOK key。非流式那条路当场被 openai4j 拦下
     * （openAiApiKey cannot be null or empty），流式这条路却把 `Authorization: Bearer `
     * 原样发给 OpenRouter，只换回一句 {"error":{"message":"Missing Authentication header"}}，
     * 用户与日志都看不出下一步该做什么。两条路必须同样地当场失败。
     */
    @Test
    @DisplayName("BYOK 通道无 API Key：流式通道当场拒绝，绝不把空 Bearer 发出去")
    void blankByokKeyFailsFastOnStreamingPath() {
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        properties.getOpenRouter().setApiKey("");           // yml/env 都没给
        setDbProvider("OPENROUTER");
        when(systemSettingService.get(eq("external.openrouter.apiKey"), any())).thenReturn("");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> factory.getStreamingChatModel(null));
        // 同步路的既有行为作为对照：它一直就是当场抛
        assertThrows(RuntimeException.class, () -> factory.getChatModel(null));

        String message = e.getMessage();
        assertNotNull(message);
        // 4010 红线：这三个子串会被前端 api.js 判成掉线并清掉会话，把真正的原因一起冲掉
        for (String forbidden : new String[]{"登录", "未授权", "请先"}) {
            assertFalse(message.contains(forbidden),
                    "BYOK 未配置的文案不得含「" + forbidden + "」，否则会被当成掉线：" + message);
        }
        assertTrue(message.contains("API Key"), "文案要点名缺的是什么：" + message);
        // dev-board#2785：设置页没有填 Key、换供应商的地方，详情只能指向真实存在的环境变量
        assertTrue(message.contains("OPENROUTER_API_KEY"), message);
        assertFalse(message.contains("设置页"), message);
        // dev-board#2611：这不是「重试一下」能好的失败。用户当场看到、历史里落下的是「还没配置模型、去哪里配」，
        // 不是通用的「操作没有完成，请重试」
        assertEquals("modelNotConfigured", AiFailureNotices.keyFor(null, e));
        assertEquals("modelNotConfigured", AiFailureNotices.keyFor(LlmErrorClassifier.classify(e), e));
    }

    @Test
    void retiredQwenIdKeepsPersistedAndIncomingSelectionsOnTheDatedRelease() {
        String oldId = "qwen/qwen3.8-max";
        String currentId = AllowedModels.QWEN_3_8_MAX.getModelId();
        when(systemSettingService.get(eq("ai.defaultModel"), any())).thenReturn(oldId);
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(oldId);
        when(systemSettingService.get(eq("ai.subagentModel"), any())).thenReturn(oldId);
        AuxModelResolver resolver = new AuxModelResolver(systemSettingService, "unused");
        assertEquals(currentId, factory.resolveDefaultModel());
        assertEquals(currentId, resolver.auxModelId());
        assertEquals(currentId, resolver.subAgentModelId(null));
        assertSame(AllowedModels.QWEN_3_8_MAX, AllowedModels.fromId(oldId));
        for (String provider : java.util.List.of("OPENROUTER", "AWD_CLOUD")) {
            setDbProvider(provider);
            assertEquals(currentId, factory.resolveEffectiveModelId(oldId));
            assertEquals(currentId, factory.resolveEffectiveModelId("default"));
            assertTrue(factory.effectiveModelSupportsVision(oldId));
        }
        setDbProvider("OLLAMA");
        assertEquals(AiModelProperties.Provider.OLLAMA, factory.resolveTarget(oldId, false).channel());
        assertFalse(factory.effectiveModelSupportsVision(oldId));
        assertEquals("qwen/unrecognised-model", AllowedModels.canonicalModelId("qwen/unrecognised-model"));
        assertNull(AllowedModels.fromId("qwen/unrecognised-model"));
    }

    @Test
    void retiredQwenIdInYamlIsCanonicalizedForAuxiliaryAndSubagentCalls() {
        String currentId = AllowedModels.QWEN_3_8_MAX.getModelId();
        AuxModelResolver resolver = new AuxModelResolver(systemSettingService, "qwen/qwen3.8-max");
        assertEquals(currentId, resolver.auxModelId());
        assertEquals(currentId, resolver.subAgentModelId("qwen/qwen3.8-max"));
        assertEquals(currentId, resolver.subAgentModelId(null));
    }

    @Test
    @DisplayName("provider 对象只发给 OpenRouter 与官方中转；自备 Key 填的其它兼容地址不带")
    void privacyRoutingOnlyGoesToOpenRouterEndpoints() {
        assertTrue(ChatModelFactory.isOpenRouterEndpoint("https://openrouter.ai/api/v1"));
        assertTrue(ChatModelFactory.isOpenRouterEndpoint("https://addin.workdeck.ai/openrouter-relay/api/v1/"));
        assertFalse(ChatModelFactory.isOpenRouterEndpoint("https://addin.workdeck.ai/other/api/v1"));
        assertFalse(ChatModelFactory.isOpenRouterEndpoint("https://api.example.com/v1"));
        assertFalse(ChatModelFactory.isOpenRouterEndpoint("https://openrouter.ai.evil.test/api/v1"));
        assertFalse(ChatModelFactory.isOpenRouterEndpoint(null));

        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5"));
        factory.setProviderRoutingForTest(routing, 30);
        String claude = "anthropic/claude-sonnet-5.5";
        String or = "https://openrouter.ai/api/v1";
        assertTrue(factory.isZdrForced(claude));
        assertFalse(factory.isZdrForced("qwen/qwen3.7-flash"));
        assertEquals("{\"allow_fallbacks\":true,\"zdr\":true}", factory.privacyProviderJson(claude, "sk-or-x", or, false), "PPT 转发的 provider 对象与本进程后台调用同一份");
        assertNull(factory.privacyProviderJson("qwen/qwen3.7-flash", "sk-or-x", or, false), "名单外不带");
        assertNull(factory.privacyProviderJson(claude, "sk-or-x", "https://api.example.com/v1", false), "非 OpenRouter 地址不带");
        assertNull(factory.privacyProviderJson(claude, "awdai_x", or, false), "国内网关不带");
        assertNull(factory.privacyProviderJson(claude, "sk-or-x", or, true), "百炼不带");
    }

    @Test
    @DisplayName("隐私路由配错会被启动检查点名；随包配置没有问题")
    void privacyRoutingConfigProblemsAreReported() throws Exception {
        com.checkba.config.AiProviderRoutingProperties bad = new com.checkba.config.AiProviderRoutingProperties();
        bad.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5", "anthropic/claude-sonet-5.5"));
        bad.setZdrHelperModel("anthropic/claude-sonnet-5.5");
        bad.setPreferredProviders(java.util.Map.of("moonshotaikimi-k3", java.util.List.of("wafer"),
                "moonshotai/kimi-k3.1-pro", java.util.List.of()));
        java.util.List<String> problems = ChatModelFactory.privacyRoutingConfigProblems(bad);
        assertEquals(3, problems.size(), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("claude-sonet-5.5")));
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(null).isEmpty());
    }

    @Test
    @DisplayName("配错的 id：随包 yml 里写着的只打 ERROR、照常启动；覆盖配置里目录外的 id 启动失败")
    void overrideWithUnknownModelFailsStartupShippedTypoOnlyLogs() {
        com.checkba.config.AiProviderRoutingProperties r = new com.checkba.config.AiProviderRoutingProperties();
        r.setZdrHelperModel("anthropic/claude-sonnet-5.5");
        r.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5", "vendor/retired-model"));
        String shipped = "zdr-models:\n  - anthropic/claude-sonnet-5.5\n  - vendor/retired-model\n";
        assertDoesNotThrow(() -> ChatModelFactory.checkPrivacyRoutingConfig(r, shipped), "随包名单只告警");
        r.setZdrModels(java.util.List.of("anthropic/claude-sonet-5.5"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ChatModelFactory.checkPrivacyRoutingConfig(r, shipped), "覆盖里的拼写错误不许静默放行");
        assertTrue(e.getMessage().contains("claude-sonet-5.5"));
        r.setZdrModels(java.util.List.of("vendor/retired"));
        assertThrows(IllegalStateException.class, () -> ChatModelFactory.checkPrivacyRoutingConfig(r, shipped),
                "截断的 id 只是随包 id 的一部分，不算随包，照样启动失败");
        r.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5"));
        assertDoesNotThrow(() -> ChatModelFactory.checkPrivacyRoutingConfig(r, ""), "全对时什么都不做");
    }

    private com.checkba.config.AiProviderRoutingProperties helperRouting() {
        com.checkba.config.AiProviderRoutingProperties r = new com.checkba.config.AiProviderRoutingProperties();
        r.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5", "deepseek/deepseek-v4-flash"));
        r.setZdrHelperModel("deepseek/deepseek-v4-flash");
        factory.setProviderRoutingForTest(r, 30);
        return r;
    }

    @Test
    @DisplayName("dev-board#2280：辅助调用替零留存模型干活时改走零留存辅助模型，否则照旧用辅助模型")
    void helperCallsForAZeroRetentionModelGoToTheZeroRetentionHelper() {
        helperRouting();
        String claude = "anthropic/claude-sonnet-5.5", aux = AllowedModels.QWEN_3_7_FLASH.getModelId();
        assertEquals("deepseek/deepseek-v4-flash", factory.helperModelId(claude));
        assertEquals("deepseek/deepseek-v4-flash", factory.zdrHelperFor(claude));
        assertEquals(aux, factory.helperModelId("qwen/qwen3.8-max"), "名单外的会话模型照旧");
        assertNull(factory.zdrHelperFor("qwen/qwen3.8-max"));
        assertEquals(aux, factory.helperModelId(null), "没有会话模型就不改");

        properties.getOpenRouter().setDefaultModel("qwen/qwen3.8-max");
        assertEquals(aux, factory.auxModelIdInEffect(), "默认模型不在名单上：照旧");
        assertFalse(factory.zeroRetentionHelpersActive());
        assertEquals("deepseek/deepseek-v4-flash",
                com.checkba.service.ai.HelperModelScope.call(claude, factory::auxModelIdInEffect),
                "显式绑定的会话模型优先于默认模型");
        assertEquals(aux, factory.auxModelIdInEffect(), "绑定只在作用域内");

        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(1L, "c", 2L, claude));
        try {
            assertEquals("deepseek/deepseek-v4-flash", factory.auxModelIdInEffect(), "工具调用按工具上下文里的会话模型");
            assertEquals(aux, com.checkba.service.ai.HelperModelScope.call("qwen/qwen3.8-max", factory::auxModelIdInEffect),
                    "显式绑定优先于工具上下文");
        } finally {
            com.checkba.service.ai.tools.ToolContextHolder.clear();
        }

        properties.getOpenRouter().setDefaultModel(claude);
        assertEquals("deepseek/deepseek-v4-flash", factory.auxModelIdInEffect(), "不属于会话的调用按用户默认模型");
        assertTrue(factory.zeroRetentionHelpersActive());
    }

    @Test
    @DisplayName("dev-board#2280：零留存会话看图用会话模型自己，它不能看图就不看；名单外照旧用辅助模型")
    void visionHelpersUseTheForcedModelItselfOrRefuse() {
        helperRouting();
        String claude = "anthropic/claude-sonnet-5.5", deepseek = "deepseek/deepseek-v4-flash";
        assertTrue(AllowedModels.supportsVision(claude) && !AllowedModels.supportsVision(deepseek), "前提：一个能看图一个不能");
        assertEquals(claude, factory.visionHelperModelId(claude));
        assertNull(factory.visionHelperModelId(deepseek), "零留存模型不能看图：拒绝，不回落到辅助模型");
        assertEquals(AllowedModels.QWEN_3_7_FLASH.getModelId(), factory.visionHelperModelId("qwen/qwen3.8-max"));
        assertTrue(ChatModelFactory.zeroRetentionNoVisionNotice().contains("图片")
                || ChatModelFactory.zeroRetentionNoVisionNotice().contains("images"));
    }

    @Test
    @DisplayName("dev-board#2280：零留存辅助模型没配或不在名单上，启动检查点名")
    void zeroRetentionHelperMustBeSetAndOnTheList() {
        com.checkba.config.AiProviderRoutingProperties r = new com.checkba.config.AiProviderRoutingProperties();
        r.setZdrModels(java.util.List.of("anthropic/claude-sonnet-5.5"));
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(r).stream().anyMatch(p -> p.contains("zdr-helper-model")), "没配");
        r.setZdrHelperModel("qwen/qwen3.7-flash");
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(r).stream().anyMatch(p -> p.contains("qwen/qwen3.7-flash")), "不在名单上");
        assertThrows(IllegalStateException.class, () -> ChatModelFactory.checkPrivacyRoutingConfig(r, ""));
        assertThrows(IllegalStateException.class, () -> ChatModelFactory.checkPrivacyRoutingConfig(r, "aux-model: qwen/qwen3.7-flash\n"),
                "随包 yml 别处出现同一个 id 也不豁免");
        r.setZdrHelperModel("anthropic/claude-sonnet-5.5");
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(r).isEmpty());
        assertTrue(ChatModelFactory.privacyRoutingConfigProblems(new com.checkba.config.AiProviderRoutingProperties()).isEmpty(),
                "零留存没开时不要求配辅助模型");
    }

    @Test
    @DisplayName("dev-board#2280 复审 1：智能模式的 auto 不当具体模型；剩下的 auto 按零留存走（fail closed）")
    void autoIsNeverTreatedAsAnUnforcedConcreteModel() {
        helperRouting();
        properties.getOpenRouter().setDefaultModel("anthropic/claude-sonnet-5.5");
        assertEquals("deepseek/deepseek-v4-flash",
                com.checkba.service.ai.HelperModelScope.call("auto", factory::auxModelIdInEffect),
                "绑定的是 auto 时往下找到默认模型");
        assertEquals("deepseek/deepseek-v4-flash", factory.zdrHelperFor("auto"), "auto 本身按零留存");
        assertNull(factory.visionHelperModelId("auto"), "auto 不能当看图的模型");
        factory.setProviderRoutingForTest(new com.checkba.config.AiProviderRoutingProperties(), 30);
        assertNull(factory.zdrHelperFor("auto"), "零留存没开时 auto 照旧");
    }

    @Test
    @DisplayName("dev-board#2280 复审 2：点名的模型在零留存约束下只有自己在名单上才照用")
    void namedModelsFollowTheZeroRetentionRule() {
        helperRouting();
        String claude = "anthropic/claude-sonnet-5.5", qwen = "qwen/qwen3.8-max";
        assertEquals("deepseek/deepseek-v4-flash", factory.namedHelperModelId(qwen, claude), "名单外的点名模型被替换");
        assertEquals(claude, factory.namedHelperModelId(claude, claude), "名单内的点名模型照用");
        assertEquals(qwen, factory.namedHelperModelId(qwen, "qwen/qwen3.7-flash"), "会话不在约束下照用点名模型");
    }

    /** 起一个假 OpenRouter，把收到的请求体记下来；BYOK 通道，只发合成文字。 */
    private java.util.List<com.fasterxml.jackson.databind.JsonNode> captureBodies(ThrowingRunnable action) throws Exception {
        var bodies = new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody());
            bodies.add(body);
            boolean stream = body.path("stream").asBoolean();
            byte[] reply = (stream ? "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    : "{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, reply.length); exchange.getResponseBody().write(reply); exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            setDbProvider("OPENROUTER");
            properties.getOpenRouter().setApiKey("sk-or-synthetic");
            properties.getOpenRouter().setBaseUrl(url);
            factory.treatAsOpenRouterEndpointForTest(url);
            action.run();
        } finally { server.stop(0); }
        return bodies;
    }

    private interface ThrowingRunnable { void run() throws Exception; }

    private void sendSuggestion(String requested, String turnModel) {
        String model = factory.suggestionModelId(requested, turnModel);
        if (model != null) factory.getChatModel(model, java.time.Duration.ofSeconds(5), 256).generate("synthetic");
    }

    @Test
    @DisplayName("0.94.4 复审 F1：零留存的一轮，建议只发给这一轮的模型本身且带 zdr=true；浏览器的模型不参与")
    void suggestionAfterAZeroRetentionTurnUsesOnlyTheTurnModel() throws Exception {
        helperRouting();
        properties.getOpenRouter().setDefaultModel("moonshotai/kimi-k3");
        String claude = "anthropic/claude-sonnet-5.5";
        var bodies = captureBodies(() -> {
            sendSuggestion("auto", claude);
            sendSuggestion("moonshotai/kimi-k3", claude);
            sendSuggestion(claude, claude);
            sendSuggestion("auto", "moonshotai/kimi-k3");
        });
        assertEquals(java.util.List.of(claude, claude, claude, "moonshotai/kimi-k3"),
                bodies.stream().map(b -> b.path("model").asText()).toList(),
                "零留存的一轮：浏览器报什么都用这一轮的模型；名单外的一轮照旧用浏览器的选择");
        for (var body : bodies.subList(0, 3)) assertTrue(body.path("provider").path("zdr").asBoolean(), body.toString());
        assertFalse(bodies.get(3).path("provider").path("zdr").asBoolean());
    }

    @Test
    @DisplayName("0.94.4 复审 S3：不知道这一轮是哪个模型跑的，零留存开着就不发建议，哪怕浏览器给了具体模型")
    void unknownTurnModelSendsNoSuggestionEvenWithAConcreteBrowserModel() throws Exception {
        helperRouting();
        properties.getOpenRouter().setDefaultModel("anthropic/claude-sonnet-5.5");
        var bodies = captureBodies(() -> {
            assertNull(factory.suggestionModelId("moonshotai/kimi-k3", null));
            assertNull(factory.suggestionModelId("anthropic/claude-sonnet-5.5", null), "名单内的浏览器模型也不行");
            assertNull(factory.suggestionModelId("auto", " "));
            sendSuggestion("moonshotai/kimi-k3", null);
        });
        assertTrue(bodies.isEmpty(), bodies.toString());
    }

    @Test
    @DisplayName("0.94.4 复审 S4：国际站平台通道（AWD_CLOUD）上零留存一轮的建议请求体带 zdr=true")
    void internationalPlatformSuggestionCarriesTheZeroRetentionFilter() throws Exception {
        helperRouting();
        properties.getOpenRouter().setDefaultModel("moonshotai/kimi-k3");
        String claude = "anthropic/claude-sonnet-5.5";
        var bodies = captureBodies(() -> {
            setDbProvider("AWD_CLOUD");
            doReturn(new PlatformAiKeyService.Resolved("sk-or-synthetic-platform", "fp", null)).when(platformAiChannel).connection();
            PlatformAiUserScope.call(7L, () -> { sendSuggestion("auto", claude); return null; });
            PlatformAiUserScope.call(7L, () -> { sendSuggestion("auto", "deepseek/deepseek-v4-flash"); return null; });
        });
        assertEquals(2, bodies.size());
        // the intl account is open-weight only: a closed-weight turn model goes out as the intl default
        assertEquals("deepseek/deepseek-v4-pro", bodies.get(0).path("model").asText());
        assertEquals("deepseek/deepseek-v4-flash", bodies.get(1).path("model").asText());
        for (var body : bodies) assertTrue(body.path("provider").path("zdr").asBoolean(), body.toString());
        verify(creditsGate, atLeastOnce()).ensureCredits(7L);
    }

    @Test
    @DisplayName("0.94.4 复审 F1：加不上零留存过滤就不发建议；国内百炼与本地模型照旧")
    void suggestionIsDroppedWithoutAZeroRetentionRouteAndOtherChannelsAreUnchanged() {
        helperRouting();
        String claude = "anthropic/claude-sonnet-5.5";
        setDbProvider("OPENROUTER");
        properties.getOpenRouter().setDefaultModel("moonshotai/kimi-k3");
        properties.getOpenRouter().setBaseUrl("https://proxy.example/v1");
        assertNull(factory.suggestionModelId("auto", claude));
        assertNull(factory.suggestionModelId(claude, claude));
        assertEquals("auto", factory.suggestionModelId("auto", "moonshotai/kimi-k3"));

        setDbProvider("OLLAMA");
        assertEquals(AiModelProperties.Provider.OLLAMA,
                factory.resolveTarget(factory.suggestionModelId("auto", claude), false).channel(), "本地模型不改走云端");

        setDbProvider("AWD_CLOUD");
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", mock(PlatformModelCatalog.class));
        when(platformAiChannel.isBailian()).thenReturn(true);
        assertEquals("auto", factory.suggestionModelId("auto", "qwen3.8-max"), "国内站照旧");
        assertEquals("auto", factory.suggestionModelId("auto", null));
    }

    @Test
    @DisplayName("0.94.4 复审 F2：版面检查在零留存下用能看图的默认模型自己；不能看图或加不上过滤就拒绝，不回落")
    void standaloneVisionUsesTheZeroRetentionDefaultModelItselfOrRefuses() throws Exception {
        helperRouting();
        String claude = "anthropic/claude-sonnet-5.5";
        var bodies = captureBodies(() -> {
            properties.getOpenRouter().setDefaultModel(claude);
            String model = factory.standaloneVisionModelId();
            assertEquals(claude, model);
            factory.getChatModel(model, java.time.Duration.ofSeconds(5)).generate("synthetic");
            properties.getOpenRouter().setDefaultModel("deepseek/deepseek-v4-flash");
            assertNull(factory.standaloneVisionModelId(), "默认模型不能看图");
            assertEquals(ChatModelFactory.zeroRetentionDefaultNoVisionNotice(), factory.standaloneVisionRefusalNotice(),
                    "默认模型不能读图：说读图的事");
            properties.getOpenRouter().setDefaultModel("moonshotai/kimi-k3");
            assertEquals(AllowedModels.QWEN_3_7_FLASH.getModelId(), factory.standaloneVisionModelId(), "名单外照旧用辅助模型");
        });
        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).path("provider").path("zdr").asBoolean(), bodies.get(0).toString());
        properties.getOpenRouter().setDefaultModel(claude);
        properties.getOpenRouter().setBaseUrl("https://proxy.example/v1");
        assertNull(factory.standaloneVisionModelId(), "加不上过滤");
        assertEquals(com.checkba.service.LangText.of(ChatModelFactory.ROUTE_NO_FILTER), factory.standaloneVisionRefusalNotice(),
                "默认模型能读图、只是连接带不上过滤：说连接的事，不怪读图");
    }

    @Test
    void defaultModelVisionNoticeCoversEveryAppLanguage() {
        assertEquals(java.util.Arrays.stream(com.checkba.util.AppLocale.values()).map(com.checkba.util.AppLocale::code)
                .collect(java.util.stream.Collectors.toSet()), ChatModelFactory.ZERO_RETENTION_DEFAULT_NO_VISION.keySet());
    }

    /** 每个语种里「留存 / 保留数据」的说法：用户可见的视觉拒绝提示一个都不许出现（dev-board#2377）。 */
    static final java.util.Map<String, java.util.List<String>> RETENTION_WORDS = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", java.util.List.of("留存", "保留数据", "不保存")),
            java.util.Map.entry("zh-TW", java.util.List.of("留存", "保留資料", "不儲存")),
            java.util.Map.entry("en-US", java.util.List.of("retention", "retain", "zdr")),
            java.util.Map.entry("ja-JP", java.util.List.of("保持", "保存しない")),
            java.util.Map.entry("ko-KR", java.util.List.of("보존", "보관")),
            java.util.Map.entry("th-TH", java.util.List.of("เก็บรักษา", "เก็บข้อมูล")),
            java.util.Map.entry("ms-MY", java.util.List.of("pengekalan", "simpan data")),
            java.util.Map.entry("id-ID", java.util.List.of("retensi", "penyimpanan data")),
            java.util.Map.entry("vi-VN", java.util.List.of("lưu giữ", "lưu trữ dữ liệu")),
            java.util.Map.entry("fr-FR", java.util.List.of("conservation", "rétention")),
            java.util.Map.entry("de-DE", java.util.List.of("speicherung", "aufbewahrung")),
            java.util.Map.entry("es-ES", java.util.List.of("retención", "conservación")),
            java.util.Map.entry("pt-BR", java.util.List.of("retenção", "armazenamento de dados")),
            java.util.Map.entry("it-IT", java.util.List.of("conservazione", "ritenzione")),
            java.util.Map.entry("ru-RU", java.util.List.of("хранени")),
            java.util.Map.entry("el-GR", java.util.List.of("διατήρηση", "αποθήκευση δεδομένων")),
            java.util.Map.entry("tr-TR", java.util.List.of("saklama", "saklanmaz")),
            java.util.Map.entry("nl-NL", java.util.List.of("bewaring", "bewaren")),
            java.util.Map.entry("hi-IN", java.util.List.of("प्रतिधारण", "संग्रहीत", "सहेजा नहीं")),
            java.util.Map.entry("ar-SA", java.util.List.of("الاحتفاظ")));

    @Test
    @DisplayName("dev-board#2377：视觉拒绝提示 20 语种齐全，且不说、不暗示任何留存承诺")
    void visionRefusalNoticesCoverEveryLanguageAndMakeNoRetentionClaim() {
        var locales = java.util.Arrays.stream(com.checkba.util.AppLocale.values()).map(com.checkba.util.AppLocale::code)
                .collect(java.util.stream.Collectors.toSet());
        assertEquals(locales, RETENTION_WORDS.keySet());
        for (var notice : java.util.List.of(ChatModelFactory.NO_VISION, ChatModelFactory.ROUTE_NO_FILTER, ChatModelFactory.CAPTURE_NO_VISION,
                ChatModelFactory.ZERO_RETENTION_DEFAULT_NO_VISION)) {
            assertEquals(locales, notice.keySet());
            notice.forEach((locale, text) -> {
                String lower = text.toLowerCase(java.util.Locale.ROOT);
                for (String word : RETENTION_WORDS.get(locale))
                    assertFalse(lower.contains(word.toLowerCase(java.util.Locale.ROOT)), locale + " 含「" + word + "」: " + text);
                assertFalse(lower.contains("zero data") || text.contains("零留存"), locale + ": " + text);
            });
        }
    }

    // ---------------- closed-weight region rule (item 302): the final guard before any request ----------------

    @Test
    @DisplayName("item 302: BYOK is not gated — a closed-weight pick is sent as chosen, whatever the region")
    void byokIsNotGated() {
        setDbProvider("OPENROUTER");
        for (AiRegionPolicy p : java.util.List.of(AiRegionFixtures.observed("HK"), AiRegionPolicy.withDefaults())) {
            factory.setAiRegionPolicyForTest(p);
            assertEquals("anthropic/claude-sonnet-5.5", factory.resolveTarget("anthropic/claude-sonnet-5.5", false).modelId());
        }
    }

    @Test
    @DisplayName("item 302: platform channel without a catalogue — switch off sends the intl default, switch on + US keeps the pick")
    void platformFinalGuardFollowsTheSwitchAndCountry() {
        setDbProvider("AWD_CLOUD");
        factory.setAiRegionPolicyForTest(AiRegionFixtures.observed("US"));
        assertEquals("deepseek/deepseek-v4-pro", factory.resolveTarget("~anthropic/claude-sonnet-latest", false).modelId());
        factory.setAiRegionPolicyForTest(AiRegionFixtures.observed("HK", "anthropic"));
        assertEquals("deepseek/deepseek-v4-pro", factory.resolveTarget("anthropic/claude-sonnet-5.5", false).modelId());
        factory.setAiRegionPolicyForTest(AiRegionFixtures.observed("US", "anthropic"));
        assertEquals("anthropic/claude-sonnet-5.5", factory.resolveTarget("anthropic/claude-sonnet-5.5", false).modelId());
    }

    // ---- dev-board#2837: the id in effect is the id really sent

    private static final String CHINA_MAX_ONLY = """
            {"currency":"CNY","marginMultiplier":1.2,"defaultModel":"qwen3.8-max","models":[{"id":"qwen3.8-max","name":"Max",
            "supportsTools":true,"supportsVision":true,"contextLength":1000000,"inputPricePerMillion":12,"outputPricePerMillion":36}]}""";

    /** The real catalogue over a canned reply. */
    private PlatformModelCatalog realCatalogue(int status, String body) {
        var catalogue = new PlatformModelCatalog(platformAiChannel,
                (method, url, key, payload) -> new com.checkba.service.account.AccountTransport.Reply(status, body),
                properties.getOpenRouter().getBaseUrl());
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        return catalogue;
    }

    /** The "model" of the request that getAuxChatModel really sends. */
    private String sentAuxModel(java.util.function.Consumer<String> baseUrl) throws Exception {
        var sent = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            sent.set(new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody()).path("model").asText());
            byte[] bytes = "{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            baseUrl.accept("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            factory.getAuxChatModel(java.time.Duration.ofSeconds(5)).generate("synthetic");
            return sent.get();
        } finally { server.stop(0); }
    }

    private void chinaPlatform() {
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.availableFor(any())).thenReturn(true);
        when(platformAiChannel.isBailian()).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("awdai_synthetic");
        when(platformAiChannel.baseUrl(anyString())).thenReturn("http://127.0.0.1:1/v1");
    }

    @Test
    @DisplayName("国内平台目录没有 flash：生效 id 就是请求里真正发出去的模型，token_usage 行也记它")
    void auxModelIdInEffectIsTheModelReallySentAndRecorded() throws Exception {
        chinaPlatform();
        realCatalogue(200, CHINA_MAX_ONLY);
        String sent = sentAuxModel(base -> when(platformAiChannel.baseUrl(anyString())).thenReturn(base));
        assertEquals("qwen3.8-max", sent);
        assertEquals(sent, factory.auxModelIdInEffect());

        var rows = mock(com.checkba.repository.TokenUsageRepository.class);
        new TokenUsageService(rows, factory, usageAccountant).recordUsage(1L, 72L, factory.auxModelIdInEffect(),
                new dev.langchain4j.model.output.TokenUsage(14_716, 5_182), null);
        var row = org.mockito.ArgumentCaptor.forClass(com.checkba.model.entity.TokenUsage.class);
        verify(rows).save(row.capture());
        assertEquals("qwen3.8-max", row.getValue().getModel());
    }

    @Test
    @DisplayName("国内平台预估从头到尾：真正发出去的模型 × 人民币目录价 × 加价（14,716 / 5,182 token → 43.58 分），账户汇率 7.1 不参与")
    void theChinaEstimatePricesTheModelReallySentInCny() {
        chinaPlatform();
        var catalogue = realCatalogue(200, CHINA_MAX_ONLY);
        var display = mock(ModelPriceDisplayService.class);
        when(display.currentRate()).thenReturn(new ModelPriceDisplayService.ChargedRate("CNY", 7.1, 1.2, "reported", "live", null));
        var cost = new com.checkba.service.ai.extraction.ExtractionCostService(
                new TokenUsageService(mock(com.checkba.repository.TokenUsageRepository.class), factory, usageAccountant), null, null);
        cost.setCatalog(catalogue);
        cost.setPriceDisplay(display);
        var cents = cost.estimateCents(factory.auxModelIdInEffect(), 14_716, 5_182, 2_102, cost.rate());
        assertNotNull(cents, "the model really sent has a catalogue price");
        assertEquals(43.58, cents.doubleValue(), 0.005);
    }

    @Test
    @DisplayName("没有同意时换成留在内地的模型：预估用的 id 跟着换，等于真正发出去的那个")
    void withoutConsentTheEstimateFollowsTheModelThatReplacesIt() throws Exception {
        chinaPlatform();
        when(platformAiChannel.usesUserKey(any())).thenReturn(true);
        var consent = mock(CrossBorderConsentService.class);
        when(consent.blocksUser(any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
        realCatalogue(200, """
                {"currency":"CNY","marginMultiplier":1.2,"defaultModel":"qwen3.8-max","mainlandModels":["qwen3.8-plus"],"models":[
                {"id":"qwen3.8-max","name":"Max","supportsTools":true,"supportsVision":true,"contextLength":1000000,"inputPricePerMillion":12,"outputPricePerMillion":36},
                {"id":"qwen3.8-plus","name":"Plus","supportsTools":true,"supportsVision":true,"contextLength":1000000,"inputPricePerMillion":3,"outputPricePerMillion":9}]}""");
        String sent = sentAuxModel(base -> when(platformAiChannel.baseUrl(anyString())).thenReturn(base));
        assertEquals("qwen3.8-plus", sent);
        assertEquals(sent, factory.auxModelIdInEffect());
        assertEquals(sent, factory.modelIdOf(factory.getAuxChatModel(java.time.Duration.ofSeconds(5))));
    }

    @Test
    @DisplayName("国际平台与自备 Key：生效 id 不变，也等于发出去的模型；本地 Ollama 是本地模型")
    void auxModelIdInEffectIsUnchangedOnTheOtherChannels() throws Exception {
        String flash = AllowedModels.QWEN_3_7_FLASH.getModelId();
        setDbProvider("OPENROUTER");
        assertEquals(flash, factory.auxModelIdInEffect());
        assertEquals(flash, sentAuxModel(base -> properties.getOpenRouter().setBaseUrl(base)));

        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.availableFor(any())).thenReturn(true);
        when(platformAiChannel.apiKey()).thenReturn("sk-or-synthetic");
        String helper = factory.helperModelId(factory.helperKeyModel()); // what the method returned before
        realCatalogue(200, """
                {"data":[{"id":"%s","context_length":1000000,"architecture":{"input_modalities":["text"],"output_modalities":["text"]},
                "supported_parameters":["tools"],"pricing":{"prompt":"0.0000001","completion":"0.0000004"}}]}""".formatted(helper));
        String sent = sentAuxModel(base -> {
            properties.getOpenRouter().setBaseUrl(base);
            when(platformAiChannel.baseUrl(anyString())).thenReturn(base);
        });
        assertEquals(helper, sent);
        assertEquals(helper, factory.auxModelIdInEffect());

        setDbProvider("OLLAMA");
        assertEquals(factory.resolveEffectiveModelId(flash), factory.auxModelIdInEffect());
        assertNotEquals(flash, factory.auxModelIdInEffect());
    }

    @Test
    @DisplayName("平台目录读不到：生效 id 不抛错（回配置的名字），记账照常落行")
    void auxModelIdInEffectNeverThrowsWhenTheCatalogueIsUnreadable() {
        chinaPlatform();
        realCatalogue(503, "{}");
        assertThrows(com.checkba.service.account.AccountException.class, () -> factory.getAuxChatModel());
        String id = assertDoesNotThrow(() -> factory.auxModelIdInEffect());
        assertEquals(AllowedModels.QWEN_3_7_FLASH.getModelId(), id);
    }

    private static final String CHINA_PLUS_ONLY = CHINA_MAX_ONLY.replace("qwen3.8-max", "qwen3.8-plus");

    /** Runs {@code call} on the China platform against a local model endpoint; {@code whileAnswering} happens during the paid call. */
    private String modelSentWhile(Runnable whileAnswering, java.util.concurrent.Callable<?> call) throws Exception {
        var sent = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            sent.set(new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody()).path("model").asText());
            whileAnswering.run();
            byte[] bytes = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"{}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12}}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            when(platformAiChannel.baseUrl(anyString())).thenReturn(base);
            call.call();
            return sent.get();
        } finally { server.stop(0); }
    }

    private final java.util.concurrent.atomic.AtomicInteger catalogueReads = new java.util.concurrent.atomic.AtomicInteger();

    /** A catalogue without a snapshot: every use reads it (counted). */
    private void freshCatalogue(int status, String body) {
        var catalogue = new PlatformModelCatalog(platformAiChannel, (method, url, key, payload) -> {
            catalogueReads.incrementAndGet();
            return new com.checkba.service.account.AccountTransport.Reply(status, body);
        }, properties.getOpenRouter().getBaseUrl());
        catalogue.retryDelayMs = 1;
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
    }

    @Test
    @DisplayName("dev-board#2837 复核 1：发送之后目录默认变了或读不到，模型对象的 id 仍是真正发出去的那个，且不再读目录")
    void theIdOfAModelObjectIsFixedWhenItIsBuilt() throws Exception {
        chinaPlatform();
        for (Runnable later : java.util.List.<Runnable>of(() -> freshCatalogue(200, CHINA_PLUS_ONLY), () -> freshCatalogue(503, "{}"))) {
            for (java.util.function.Supplier<ChatLanguageModel> build : java.util.List.<java.util.function.Supplier<ChatLanguageModel>>of(
                    () -> factory.getAuxChatModel(), () -> factory.getAuxChatModel(java.time.Duration.ofSeconds(5)))) {
                freshCatalogue(200, CHINA_MAX_ONLY);
                var model = new java.util.concurrent.atomic.AtomicReference<ChatLanguageModel>();
                String sent = modelSentWhile(later, () -> {
                    model.set(build.get());
                    return model.get().generate("synthetic");
                });
                assertEquals("qwen3.8-max", sent);
                int reads = catalogueReads.get();
                assertEquals(sent, factory.modelIdOf(model.get()));
                assertEquals(reads, catalogueReads.get(), "no catalogue read after the call");
            }
        }
    }

    @Test
    @DisplayName("dev-board#2837 复核 1：真实调用方（尽调结构化调用）在目录默认变了、读不到时都记真正发出去的模型，记账不再读目录")
    void aRealCallerRecordsTheModelReallySent() throws Exception {
        chinaPlatform();
        for (Runnable later : java.util.List.<Runnable>of(() -> freshCatalogue(200, CHINA_PLUS_ONLY), () -> freshCatalogue(503, "{}"))) {
            freshCatalogue(200, CHINA_MAX_ONLY);
            TokenUsageService usage = mock(TokenUsageService.class);
            var gateway = new com.checkba.service.dd.DdAiGateway(factory, usage, new com.fasterxml.jackson.databind.ObjectMapper());
            var readsWhenAnswered = new java.util.concurrent.atomic.AtomicInteger();
            String sent = modelSentWhile(() -> { later.run(); readsWhenAnswered.set(catalogueReads.get()); },
                    () -> gateway.structured(1L, 72L, "synthetic", "synthetic"));
            assertEquals("qwen3.8-max", sent);
            assertEquals(readsWhenAnswered.get(), catalogueReads.get(), "no catalogue read after the call");
            verify(usage).recordUsage(eq(1L), eq(72L), eq(sent), any(), eq("dd-workflow"));
        }
    }

    @Test
    @DisplayName("dev-board#2837 复核 1：自备 Key、本地 Ollama、点名的模型同样按对象记；不是本工厂交出的对象给配置的名字，不读目录")
    void modelIdOfOnTheOtherChannels() {
        String flash = AllowedModels.QWEN_3_7_FLASH.getModelId();
        setDbProvider("OPENROUTER");
        assertEquals(flash, factory.modelIdOf(factory.getAuxChatModel()));
        String named = "anthropic/claude-sonnet-5.5";
        assertEquals(named, factory.modelIdOf(factory.getChatModel(named)));
        setDbProvider("OLLAMA");
        assertEquals(factory.resolveEffectiveModelId(flash), factory.modelIdOf(factory.getAuxChatModel()));
        assertEquals(flash, factory.modelIdOf(mock(ChatLanguageModel.class)));
    }

    /** dev-board#2863: the assignment card names the user's own model without asking anyone. */
    @Test
    void knownModelNameOnAnOwnAccount() {
        var own = mock(com.checkba.service.ai.own.OwnAiRouting.class);
        when(own.active()).thenReturn(true);
        when(own.activeProvider()).thenReturn(java.util.Optional.of(com.checkba.service.ai.own.OwnAiProvider.DEEPSEEK));
        when(own.selectableModels()).thenReturn(java.util.List.of(
                new com.checkba.service.ai.own.OwnAiProvider.ModelOption("listed", "Listed Pro", false),
                new com.checkba.service.ai.own.OwnAiProvider.ModelOption("typed-in", "typed-in", false)));
        when(own.modelFor(any())).thenAnswer(inv -> inv.getArgument(0));
        factory.setOwnAiRoutingForTest(own);
        assertEquals("Listed Pro", factory.knownModelName("listed"));
        assertEquals("DeepSeek · typed-in", factory.knownModelName("typed-in"));
        assertEquals("DeepSeek · not-listed", factory.knownModelName("not-listed"));
        when(own.modelFor(any())).thenThrow(new com.checkba.service.ai.own.OwnAiException(
                com.checkba.service.ai.own.OwnAiProvider.CUSTOM, com.checkba.service.ai.own.OwnAiException.Reason.MODEL_UNAVAILABLE));
        assertNull(factory.knownModelName("listed"));
        verifyNoInteractions(platformAiChannel, creditsGate);
    }
    // dev-board#2910: helper-only entries must reach the wire, and accounting must keep that same id.
    private static final String SMALL = "qwen3.8-flash";
    private static final String FLASH_ROW = """
            {"id":"qwen3.8-flash","name":"Flash","supportsTools":true,"supportsVision":true,
             "contextLength":1000000,"inputPricePerMillion":0.1,"outputPricePerMillion":0.4}""";

    private PlatformModelCatalog smallCatalogue(boolean menu) {
        String body = menu ? CHINA_MAX_ONLY.replace("\"models\":[", "\"models\":[" + FLASH_ROW + ",")
                : CHINA_MAX_ONLY.stripTrailing().replaceFirst("}\\z", ",\"helperModels\":[" + FLASH_ROW + "]}");
        var real = realCatalogue(200, body);
        var snapshot = real.current();
        var catalog = spy(real);
        doReturn(snapshot).when(catalog).current();
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
        return catalog;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void smallHelperSendsFlashFromOneSnapshotAndKeepsTheSentId(boolean inMenu) throws Exception {
        chinaPlatform();
        var catalog = smallCatalogue(inMenu);
        var selected = new java.util.concurrent.atomic.AtomicReference<ChatLanguageModel>();
        String sent = modelSentWhile(() -> freshCatalogue(503, "{}"), () -> {
            selected.set(factory.getSmallHelperModel());
            return selected.get().generate("synthetic");
        });
        assertEquals(SMALL, sent);
        assertEquals(sent, factory.modelIdOf(selected.get()));
        verify(catalog, times(1)).current();
    }

    @Test
    void smallHelperHonorsExplicitChoiceAndMissingFlash() {
        chinaPlatform();
        smallCatalogue(false);
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("  ");
        assertEquals(SMALL, factory.modelIdOf(factory.getSmallHelperModel()));
        assertEquals(SMALL, factory.smallHelperModelIdInEffect());
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn("qwen3.8-max");
        assertSame(factory.getAuxChatModel(), factory.getSmallHelperModel());
        assertEquals("qwen3.8-max", factory.smallHelperModelIdInEffect());
        when(systemSettingService.get(eq("ai.auxModel"), any())).thenReturn(null);
        var real = realCatalogue(200, CHINA_MAX_ONLY);
        var snapshot = real.current();
        var catalog = spy(real);
        doReturn(snapshot).when(catalog).current();
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
        assertEquals("qwen3.8-max", factory.modelIdOf(factory.getSmallHelperModel()));
        verify(catalog, times(1)).current();
        assertSame(factory.getAuxChatModel(), factory.getSmallHelperModel());
    }

    @Test
    void smallHelperLeavesOtherChannelsAndZeroRetentionAlone() {
        chinaPlatform();
        smallCatalogue(false);
        assertEquals(SMALL, factory.modelIdOf(factory.getSmallHelperModel()));
        setDbProvider("OLLAMA");
        assertSame(factory.getAuxChatModel(), factory.getSmallHelperModel());
        setDbProvider("OPENROUTER");
        assertSame(factory.getAuxChatModel(), factory.getSmallHelperModel());
        helperRouting();
        HelperModelScope.run("anthropic/claude-sonnet-5.5", () -> {
            var small = factory.getSmallHelperModel();
            assertSame(factory.getAuxChatModel(), small);
            assertEquals("deepseek/deepseek-v4-flash", factory.modelIdOf(small));
        });
        setDbProvider("AWD_CLOUD");
        when(platformAiChannel.isBailian()).thenReturn(false);
        when(platformAiChannel.apiKey()).thenReturn("synthetic-intl-key");
        realCatalogue(200, """
                {"data":[{"id":"deepseek/deepseek-v4-flash","context_length":1000000,"architecture":{"input_modalities":["text"],"output_modalities":["text"]},
                "supported_parameters":["tools"],"pricing":{"prompt":"0.0000001","completion":"0.0000004"}}]}""");
        assertSame(factory.getAuxChatModel(), factory.getSmallHelperModel());
        assertEquals("deepseek/deepseek-v4-flash", factory.modelIdOf(factory.getSmallHelperModel()));
        var own = mock(com.checkba.service.ai.own.OwnAiRouting.class);
        when(own.active()).thenReturn(true);
        when(own.auxModel()).thenReturn("own-small");
        when(own.modelFor(any())).thenAnswer(inv -> inv.getArgument(0));
        ChatLanguageModel ownModel = mock(ChatLanguageModel.class);
        when(own.blocking("own-small")).thenReturn(ownModel);
        factory.setOwnAiRoutingForTest(own);
        var selected = factory.getSmallHelperModel();
        assertSame(ownModel, DsmlSafeChatModel.unwrap(selected));
        assertEquals(factory.modelIdOf(factory.getAuxChatModel()), factory.modelIdOf(selected));
        assertEquals("own-small", factory.modelIdOf(selected));
    }

    @Test
    void smallHelperRetainsMainlandFallbackAndTheLiveConsentGate() {
        chinaPlatform();
        var catalog = smallCatalogue(false);
        var original = catalog.current();
        var consent = mock(CrossBorderConsentService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
        when(platformAiChannel.usesUserKey(72L)).thenReturn(true);
        when(consent.hasUserConsent(72L)).thenReturn(false);
        var mainland = new PlatformModelCatalog.Catalog(original.provider(), original.currency(), original.defaultModel(),
                original.marginMultiplier(), original.models(), 0, java.util.Set.of(SMALL), original.helperModels(), java.util.Set.of(), null);
        doReturn(mainland).when(catalog).current();
        var selected = PlatformAiUserScope.call(72L, factory::getSmallHelperModel);
        assertEquals(SMALL, factory.modelIdOf(selected));
        verify(consent, never()).requireForUserCall(any(), anyBoolean());
        var maxOnlyMainland = new PlatformModelCatalog.Catalog(original.provider(), original.currency(), original.defaultModel(),
                original.marginMultiplier(), original.models(), 0, java.util.Set.of("qwen3.8-max"), original.helperModels(), java.util.Set.of(), null);
        doReturn(maxOnlyMainland).when(catalog).current();
        assertEquals("qwen3.8-max", PlatformAiUserScope.call(72L, () -> factory.modelIdOf(factory.getSmallHelperModel())));
        doThrow(new IllegalStateException("consent revoked")).when(consent).requireForUserCall(72L, false);
        // Built while flash was mainland, then the list changed: the same model must check again before sending.
        assertThrows(IllegalStateException.class, () -> selected.generate("synthetic"));
        assertEquals(SMALL, factory.modelIdOf(selected));
        verify(consent).requireForUserCall(72L, false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"title", "full", "quick", "episode", "memory"})
    void smallFeaturesSendAndRecordFlash(String feature) throws Exception {
        chinaPlatform();
        var catalog = smallCatalogue(false);
        TokenUsageService usage = mock(TokenUsageService.class);
        var protector = new com.checkba.service.ai.context.LegalInfoProtector();
        var summarizer = new com.checkba.service.ai.context.ConversationSummarizer(factory, protector, usage);
        java.util.List<dev.langchain4j.data.message.ChatMessage> messages = java.util.Collections.nCopies(16,
                dev.langchain4j.data.message.UserMessage.from("审查合同"));
        String sent = modelSentWhile(() -> freshCatalogue(503, "{}"), () -> PlatformAiUserScope.call(72L, () -> {
            switch (feature) {
                case "title" -> {
                    var service = mock(com.checkba.service.ProjectAiMessageService.class, CALLS_REAL_METHODS);
                    doNothing().when(service).updateConversationTitle(anyString(), anyString());
                    var orchestrator = mock(AgentOrchestrator.class, CALLS_REAL_METHODS);
                    org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "chatModelFactory", factory);
                    org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "messageService", service);
                    org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "tokenUsageService", usage);
                    org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "sseEmitterService", mock(SseEmitterService.class));
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "submitConversationTitle",
                            "conv-small", "审查合同", "qwen3.8-max", 1L);
                    verify(service, timeout(5000)).updateConversationTitle(eq("conv-small"), anyString());
                }
                case "full" -> summarizer.generateSummary(messages, 1L, "conv-small");
                case "quick" -> summarizer.generateQuickSummary(messages);
                case "episode" -> summarizer.generateEpisode(messages, "conv-small", 1L);
                case "memory" -> {
                    var manager = mock(com.checkba.service.ai.memory.MemoryManager.class);
                    var pipeline = new com.checkba.service.ai.memory.MemoryPipelineService(manager, summarizer,
                            mock(com.checkba.service.ai.context.ContextCompressor.class),
                            mock(com.checkba.version.memory.MemorySyncService.class));
                    pipeline.onConversationTurnCompleted("conv-small", "1", 72L, messages, null, "qwen3.8-max");
                    verify(manager).updateConversationSummary(eq("conv-small"), any(), any(), any(), any(), any(), anyInt(), eq(16), isNull());
                }
                default -> throw new AssertionError(feature);
            }
            return null;
        }));
        assertEquals(SMALL, sent);
        verify(catalog, times(1)).current();
        verify(usage).recordUsage(eq(feature.equals("quick") ? null : 1L), eq(72L), eq(SMALL),
                argThat(u -> u.inputTokenCount() == 10 && u.outputTokenCount() == 2), eq(feature.equals("quick") ? null : "conv-small"));
    }

    @Test
    void analysisStillSendsAndRecordsTheOldHelperWhenFlashIsOffered() throws Exception {
        chinaPlatform();
        smallCatalogue(false);
        assertEquals(SMALL, factory.modelIdOf(factory.getSmallHelperModel()));
        TokenUsageService usage = mock(TokenUsageService.class);
        var gateway = new com.checkba.service.dd.DdAiGateway(factory, usage, new com.fasterxml.jackson.databind.ObjectMapper());
        String sent = modelSentWhile(() -> {}, () -> gateway.structured(1L, 72L, "synthetic", "synthetic"));
        assertEquals("qwen3.8-max", sent);
        verify(usage).recordUsage(eq(1L), eq(72L), eq(sent), any(), eq("dd-workflow"));
    }

}
