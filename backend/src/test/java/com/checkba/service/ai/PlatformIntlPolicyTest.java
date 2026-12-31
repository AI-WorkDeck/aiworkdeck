// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * International platform channel: our OpenRouter account is restricted to open-weight models (closed-weight models are refused with 403 "violation of
 * provider Terms Of Service"). Policy: hide those families, default DeepSeek V4 Pro, higher
 * tier and backup Kimi K3, DeepSeek V4 Pro where Kimi K3 fails or is missing; every request carries zdr, data_collection=deny, a per-model
 * allow-list and the mainland-China never-use list. cn (Bailian) unchanged.
 */
class PlatformIntlPolicyTest {

    private static final String ROW = "{\"id\":\"%s\",\"architecture\":{\"input_modalities\":%s,\"output_modalities\":[\"text\"]},"
            + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.00001\"}}";
    private static final List<String> IGNORED_HOSTS =
            List.of("DeepSeek", "Moonshot AI", "Alibaba", "Baidu", "SiliconFlow", "StreamLake", "GMICloud");

    private static String row(String id, boolean vision) {
        return String.format(ROW, id, vision ? "[\"text\",\"image\"]" : "[\"text\"]");
    }

    private static String listing(String... rows) {
        return "{\"data\":[" + String.join(",", rows) + "]}";
    }

    private static final String FULL = listing(row("anthropic/claude-sonnet-5.5", true), row("openai/gpt-5.6-terra", true),
            row("google/gemini-3.6-flash", true), row("deepseek/deepseek-v4-pro", false), row("moonshotai/kimi-k3", true),
            row("x-ai/grok-4.3", true), row("deepseek/deepseek-v4-flash", false), row("qwen/qwen3.7-flash", true));

    private PlatformModelCatalog catalogServing(String body) {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null));
        AccountTransport transport = (method, url, key, b) -> new AccountTransport.Reply(200, body);
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, transport, "https://openrouter.ai/api/v1");
        catalog.retryDelayMs = 0;
        return catalog;
    }

    // ---------------- catalogue ----------------

    @Test
    @DisplayName("intl 目录隐藏 anthropic/ openai/ google/，默认模型是 DeepSeek V4 Pro")
    void intlCatalogueHidesBlockedFamiliesAndDefaultsToV4Pro() {
        PlatformModelCatalog.Catalog c = catalogServing(FULL).current();
        assertTrue(c.models().stream().noneMatch(m -> m.id().startsWith("anthropic/")
                || m.id().startsWith("openai/") || m.id().startsWith("google/")), c.models().toString());
        assertTrue(c.models().stream().anyMatch(m -> m.id().equals("moonshotai/kimi-k3")));
        assertEquals("deepseek/deepseek-v4-pro", c.defaultModel());
    }

    @Test
    @DisplayName("OpenRouter 的 ~ 别名（~anthropic/claude-sonnet-latest 等）同样被屏蔽：不进目录，选了回落默认")
    void tildeAliasesOfBlockedFamiliesAreBlocked() throws Exception {
        PlatformIntlProperties p = PlatformIntlProperties.defaults();
        assertTrue(p.isBlocked("~anthropic/claude-sonnet-latest"));
        assertTrue(p.isBlocked("~openai/gpt-latest"));
        assertTrue(p.isBlocked("~google/gemini-flash-latest"));
        assertFalse(p.isBlocked("~moonshotai/kimi-latest"));
        PlatformModelCatalog catalog = catalogServing(FULL);
        String withAliases = listing(row("~anthropic/claude-sonnet-latest", true), row("~google/gemini-flash-latest", true),
                row("deepseek/deepseek-v4-pro", true));
        assertTrue(catalog.parse(withAliases, false, null).models().stream().noneMatch(m -> m.id().startsWith("~")));
        assertEquals("deepseek/deepseek-v4-pro", catalog.resolve("~anthropic/claude-sonnet-latest"));
    }

    @Test
    @DisplayName("官网下发的默认是被屏蔽的模型时也不用它；V4 Pro 不在目录里就用备用模型 Kimi K3")
    void blockedServerDefaultIsIgnoredAndTheBackupCoversAMissingV4Pro() throws Exception {
        PlatformModelCatalog catalog = catalogServing(FULL);
        assertEquals("deepseek/deepseek-v4-pro",
                catalog.parse(FULL, false, "anthropic/claude-sonnet-5.5").defaultModel());
        String noV4Pro = listing(row("anthropic/claude-sonnet-5.5", true), row("x-ai/grok-4.3", true),
                row("deepseek/deepseek-v4-flash", false), row("moonshotai/kimi-k3", true));
        assertEquals("moonshotai/kimi-k3", catalog.parse(noV4Pro, false, null).defaultModel());
    }

    @Test
    @DisplayName("显式选择或保存为默认的被屏蔽模型回落到 intl 默认，不报错；其它未知模型照旧报错")
    void explicitBlockedPickFallsBackToIntlDefault() {
        PlatformModelCatalog catalog = catalogServing(FULL);
        assertEquals("deepseek/deepseek-v4-pro", catalog.resolve("anthropic/claude-sonnet-5.5"));
        assertEquals("deepseek/deepseek-v4-pro", catalog.resolve("openai/gpt-5.6-terra"));
        assertEquals("deepseek/deepseek-v4-pro", catalog.resolve("google/gemini-3.6-flash"));
        assertEquals("moonshotai/kimi-k3", catalog.resolve("moonshotai/kimi-k3"));
        assertThrows(AccountException.class, () -> catalog.resolve("nobody/not-a-model"));
    }

    @Test
    @DisplayName("Auto 在 intl：路由给出的模型被屏蔽时，DEEP/带图 → Kimi K3，其余 → V4 Pro")
    void adaptKeepsAutoOnIntlModels() {
        PlatformModelCatalog catalog = catalogServing(FULL);
        var balanced = new SmartModelRouter.RouteDecision("auto", "anthropic/claude-sonnet-5.5", "Claude",
                SmartModelRouter.Tier.BALANCED, "medium", true);
        assertEquals("deepseek/deepseek-v4-pro", catalog.adapt(balanced, false).effectiveModelId());
        var deep = new SmartModelRouter.RouteDecision("auto", "anthropic/claude-sonnet-5.5", "Claude",
                SmartModelRouter.Tier.DEEP, "high", true);
        assertEquals("moonshotai/kimi-k3", catalog.adapt(deep, false).effectiveModelId());
        assertEquals("moonshotai/kimi-k3", catalog.adapt(balanced, true).effectiveModelId(), "V4 Pro 不能看图");

        PlatformModelCatalog noKimi = catalogServing(listing(row("x-ai/grok-4.3", true), row("deepseek/deepseek-v4-pro", false)));
        assertEquals("deepseek/deepseek-v4-pro", noKimi.adapt(deep, false).effectiveModelId(), "Kimi K3 不在目录里：改用 V4 Pro，不是 Grok 4.3");
    }

    @Test
    @DisplayName("Auto 带图而 Kimi K3 不在目录里：不用看不了图的 V4 Pro，也不用没有可用主机的模型")
    void adaptWithPicturesAndNoKimiTakesAModelThatCanReadThem() {
        var balanced = new SmartModelRouter.RouteDecision("auto", "moonshotai/kimi-k3", "Kimi",
                SmartModelRouter.Tier.BALANCED, "medium", true);
        PlatformModelCatalog noKimi = catalogServing(listing(row("deepseek/deepseek-v4-pro", false),
                row("qwen/qwen3.7-flash", true), row("x-ai/grok-4.3", true)));
        assertEquals("x-ai/grok-4.3", noKimi.adapt(balanced, true).effectiveModelId());
    }

    @Test
    @DisplayName("intl 故障转移不落到 qwen（只有阿里主机）：换到 Kimi K3；Kimi K3 失败、试过或不在目录里才是 V4 Pro")
    void intlFailoverUsesIntlChain() {
        PlatformModelCatalog catalog = catalogServing(FULL);
        List<String> configured = List.of("deepseek/deepseek-v4-flash", "qwen/qwen3.7-flash");
        assertEquals("deepseek/deepseek-v4-pro", catalog.failover(configured, "moonshotai/kimi-k3", Set.of(), false));
        assertEquals("moonshotai/kimi-k3", catalog.failover(configured, "deepseek/deepseek-v4-pro",
                Set.of("deepseek/deepseek-v4-pro"), false));
        assertEquals("moonshotai/kimi-k3", catalog.failover(configured, "x-ai/grok-4.3", Set.of("x-ai/grok-4.3"), false));
        assertEquals("deepseek/deepseek-v4-pro", catalog.failover(configured, "x-ai/grok-4.3",
                Set.of("x-ai/grok-4.3", "moonshotai/kimi-k3"), false), "Kimi K3 was tried");
        PlatformModelCatalog noKimi = catalogServing(listing(row("x-ai/grok-4.3", true), row("deepseek/deepseek-v4-pro", false)));
        assertEquals("deepseek/deepseek-v4-pro", noKimi.failover(configured, "z-ai/glm-5.2", Set.of("z-ai/glm-5.2"), false));
    }

    @Test
    @DisplayName("intl 故障转移：两个备用都试过就没有第三个；带图时不落到看不了图的 V4 Pro")
    void intlFailoverHasNoThirdModelAndKeepsPicturesReadable() {
        PlatformModelCatalog catalog = catalogServing(FULL);
        assertNull(catalog.failover(List.of(), "moonshotai/kimi-k3",
                Set.of("deepseek/deepseek-v4-pro", "moonshotai/kimi-k3"), false));
        assertEquals("moonshotai/kimi-k3", catalog.failover(List.of(), "x-ai/grok-4.3", Set.of("x-ai/grok-4.3"), true));
        assertNull(catalog.failover(List.of(), "moonshotai/kimi-k3", Set.of("moonshotai/kimi-k3"), true));
    }

    @Test
    @DisplayName("intl 有一个模型没配置：跳过它，另一个照样可用")
    void anUnsetIntlModelIsSkipped() {
        PlatformIntlProperties p = PlatformIntlProperties.defaults();
        p.setDefaultModel(null);
        PlatformModelCatalog catalog = catalogServing(FULL);
        catalog.setIntlPropertiesForTest(p);
        assertEquals("moonshotai/kimi-k3", catalog.failover(List.of(), "x-ai/grok-4.3", Set.of("x-ai/grok-4.3"), false));
        var deep = new SmartModelRouter.RouteDecision("auto", "moonshotai/kimi-k3", "Kimi",
                SmartModelRouter.Tier.DEEP, "high", true);
        assertEquals("moonshotai/kimi-k3", catalog.adapt(deep, false).effectiveModelId());
        p.setDefaultModel("deepseek/deepseek-v4-pro");
        p.setFallbackModel(null);
        assertEquals("deepseek/deepseek-v4-pro", catalog.failover(List.of(), "x-ai/grok-4.3", Set.of("x-ai/grok-4.3"), false));
    }

    // ---------------- factory: provider preferences and helpers ----------------

    private SystemSettingService settings;
    private PlatformAiChannel channel;
    private ChatModelFactory factory;
    private final ObjectMapper json = new ObjectMapper();

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path state;

    @BeforeEach
    void setUpFactory() {
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        channel = mock(PlatformAiChannel.class);
        when(channel.apiKey()).thenReturn("sk-or-v1-platform");
        when(channel.connection()).thenAnswer(inv -> new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp-p", null,
                channel.isBailian() ? "bailian" : "openrouter",
                channel.isBailian() ? "https://cn.example/v1" : "https://openrouter.ai/api/v1", null));
        factory = newFactory();
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setZdrModels(List.of("deepseek/deepseek-v4-flash"));
        routing.setZdrHelperModel("deepseek/deepseek-v4-flash");
        routing.setPreferredProviders(java.util.Map.of("moonshotai/kimi-k3", List.of("wafer")));
        factory.setProviderRoutingForTest(routing, 30);
    }

    /** With the current {@link #settings} and {@link #channel}. */
    private ChatModelFactory newFactory() {
        return newFactory("https://openrouter.ai/api/v1");
    }

    private ChatModelFactory newFactory(String baseUrl) {
        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("sk-or-static-key");
        properties.getOpenRouter().setBaseUrl(baseUrl);
        ChatModelFactory f = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(
                        mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(System.getProperty("java.io.tmpdir")),
                        "test"));
        f.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        return f;
    }

    private JsonNode provider(OpenRouterStreamingChatModel.ProviderRouting r) throws Exception {
        assertNotNull(r, "intl requests must carry a provider object");
        return json.readTree(OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}", r)).path("provider");
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private void assertIntlPolicy(JsonNode p, List<String> only) {
        assertTrue(p.path("zdr").asBoolean(), p.toString());
        assertEquals("deny", p.path("data_collection").asText(), p.toString());
        assertEquals(only, strings(p.path("only")), p.toString());
        assertEquals(IGNORED_HOSTS, strings(p.path("ignore")), p.toString());
        assertFalse(p.has("order"), "priority order must not point outside the allow-list: " + p);
    }

    @Test
    @DisplayName("没有任何可用主机的三个模型：国际站平台通道不提供，保存成默认时回到真正的默认模型；国内站、自备 Key 不受影响")
    void modelsWithoutAnUsableHostAreNotOfferedOnIntlOnly() {
        List<String> gone = List.of("qwen/qwen3.8-max-0902", "qwen/qwen3.8-max", "qwen/qwen3.8-max-0902:batch", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite");
        for (String id : gone) assertTrue(factory.notOffered(id), id);
        for (String id : List.of("qwen/qwen3.8-max-prime", "deepseek/deepseek-v4-pro", "moonshotai/kimi-k3", "x-ai/grok-4.3")) assertFalse(factory.notOffered(id), id);

        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogServing(FULL));
        when(channel.availableFor(any())).thenReturn(true);
        when(settings.get(eq("ai.defaultModel"), any())).thenReturn("qwen/qwen3.7-flash");
        assertEquals("deepseek/deepseek-v4-pro", factory.resolveDefaultModel());
        assertEquals("deepseek/deepseek-v4-pro", factory.resolveTarget(null, false).modelId());
        assertEquals("deepseek/deepseek-v4-pro", factory.resolveTarget("auto", false).modelId());
        when(settings.get(eq("ai.defaultModel"), any())).thenReturn("moonshotai/kimi-k3");
        assertEquals("moonshotai/kimi-k3", factory.resolveDefaultModel(), "any other saved default is kept");

        when(channel.isBailian()).thenReturn(true);   // China site
        for (String id : gone) assertFalse(factory.notOffered(id), id);
        when(channel.isBailian()).thenReturn(false);
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");   // own key
        for (String id : gone) assertFalse(factory.notOffered(id), id);
    }

    @Test
    @DisplayName("已存的下架模型：对话回到站点默认，常设交办原样保留；设置里不能再选；国内站不变")
    void aStoredModelNoLongerOfferedFallsBackInChatAndIsKeptInAnAssignment() {
        List<String> gone = List.of("qwen/qwen3.8-max-0902", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite");
        String kept = "moonshotai/kimi-k3";
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogServing(listing(
                row("deepseek/deepseek-v4-pro", false), row(kept, true), row(gone.get(0), true), row(gone.get(1), true), row(gone.get(2), true))));
        for (String id : gone) {
            assertFalse(factory.isAvailableModel(id), id);
            assertEquals("deepseek/deepseek-v4-pro", factory.adaptPlatformRoute(picked(id), false).effectiveModelId(), id);
            assertEquals(id, factory.adaptPlatformRoute(picked(id), false, true).effectiveModelId(), id);
        }
        String saved = "qwen/qwen3.8-max";   // as stored before the dated release
        assertFalse(factory.isAvailableModel(saved));
        var chat = factory.adaptPlatformRoute(picked(saved), false);
        assertEquals("deepseek/deepseek-v4-pro", chat.effectiveModelId());
        assertEquals(saved, chat.requestedModel());
        assertEquals(gone.get(0), factory.adaptPlatformRoute(picked(saved), false, true).effectiveModelId());
        assertTrue(factory.isAvailableModel(kept));
        assertEquals(kept, factory.adaptPlatformRoute(picked(kept), false).effectiveModelId());
        // internal calls name such a model on purpose (the autocomplete reviewer)
        assertEquals(gone.get(0), factory.resolveTarget(gone.get(0), false).modelId());

        when(channel.isBailian()).thenReturn(true);   // China site
        for (String id : gone) {
            assertTrue(factory.isAvailableModel(id), id);
            assertEquals(id, factory.adaptPlatformRoute(picked(id), false).effectiveModelId(), id);
        }
    }

    @Test
    @DisplayName("官网清单整体筛选（dev-board#2286）：只管国际站平台通道；对话回默认、按名字调用不变；旧清单不停交办，新清单才停")
    void theWebsitesListLeavesModelsOutOnIntlOnly() {
        String kept = "moonshotai/kimi-k3", gone = "x/no-host", v4 = "deepseek/deepseek-v4-pro";
        PlatformModelCatalog catalog = catalogServing(listing(row(gone, true), row(v4, false), row(kept, true)));
        String[] body = {"{\"models\":[{\"id\":\"" + v4 + "\"},{\"id\":\"" + kept + "\"}]}"};
        long[] now = {1_000_000};
        PlatformOfferedModels offered = new PlatformOfferedModels((method, url, key, b) -> body[0] == null
                ? new AccountTransport.Reply(503, null) : new AccountTransport.Reply(200, body[0]),
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.workdeck.ai"), state.toString());
        offered.clock = () -> now[0];
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
        factory.setOfferedModelsForTest(offered);
        catalog.setOfferedModelsForTest(offered);
        when(channel.availableFor(any())).thenReturn(true);

        assertFalse(factory.notOffered(gone), "no list read yet: as before");
        assertTrue(factory.offeredForMenu().lacks(gone));
        assertTrue(factory.notOffered(gone));
        assertFalse(factory.notOffered(kept));
        assertFalse(factory.isAvailableModel(gone));
        assertTrue(factory.isAvailableModel(kept));
        assertEquals(v4, factory.adaptPlatformRoute(picked(gone), false).effectiveModelId());
        assertEquals(gone, factory.adaptPlatformRoute(picked(gone), false, true).effectiveModelId(), "a running assignment keeps its model");
        assertEquals(gone, factory.resolveTarget(gone, false).modelId(), "internal calls name a model on purpose");
        when(settings.get(eq("ai.defaultModel"), any())).thenReturn(gone);
        assertEquals(v4, factory.resolveDefaultModel());
        assertTrue(factory.assignmentModelNotOffered(gone));
        assertFalse(factory.assignmentModelNotOffered(kept));

        body[0] = null;
        now[0] += 400_000;
        assertFalse(factory.assignmentModelNotOffered(gone), "an old list must not stop an assignment");
        assertTrue(factory.notOffered(gone), "the menu keeps the last list");

        when(channel.isBailian()).thenReturn(true);   // China site
        assertFalse(factory.notOffered(gone));
        assertNull(factory.offeredForMenu());
        when(channel.isBailian()).thenReturn(false);
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");   // own key
        assertFalse(factory.notOffered(gone));
        assertNull(factory.offeredForMenu());
    }

    /** Real channel: a firm account on the international site gets a gateway key there, which the site alone does not tell. */
    @org.junit.jupiter.params.ParameterizedTest(name = "China site {0}, gateway key {1}, {2}: not offered = {3}")
    @org.junit.jupiter.params.provider.CsvSource({
            "false, true,  AWD_CLOUD,  false",   // firm account
            "false, false, OPENROUTER, false",   // own key
            "false, false, OLLAMA,     false",
            "true,  true,  AWD_CLOUD,  false",
            "false, false, AWD_CLOUD,  true"})
    void onlyTheInternationalPlatformChannelLeavesModelsOut(boolean chinaSite, boolean gatewayKey, String provider, boolean notOffered) {
        String url = (chinaSite ? "https://www.aiworkdeck.com" : "https://www.workdeck.ai") + "/api/account/ai/v1";
        var account = mock(com.checkba.service.account.AccountService.class);
        when(account.domesticAiPlatform()).thenReturn(chinaSite);
        when(account.platformAiBaseUrl()).thenReturn(url);
        when(account.isConnected()).thenReturn(true);
        when(account.accountFingerprintOrNull()).thenReturn("acct");
        when(account.fetchAiKey()).thenReturn(gatewayKey
                ? java.util.Map.of("provider", "bailian", "apiKey", "awdai_test", "baseUrl", url, "defaultModel", "qwen3.8-flash")
                : java.util.Map.of("openrouterKey", "sk-or-test"));
        channel = new PlatformAiChannel(account, mock(PlatformAiKeyService.class), true, state.toString());
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn(provider);
        ChatModelFactory f = newFactory();
        for (String id : List.of("qwen/qwen3.8-max-0902", "qwen/qwen3.8-max", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite")) {
            assertEquals(notOffered, f.notOffered(id), id);
        }
        if (chinaSite || !gatewayKey) return;
        // Firm account: its own list decides. These models are not on it, so they cannot be saved and chat uses its default.
        org.springframework.test.util.ReflectionTestUtils.setField(f, "platformModelCatalog", new PlatformModelCatalog(channel,
                (method, u, key, body) -> new AccountTransport.Reply(200, "{\"currency\":\"USD\",\"marginMultiplier\":1.2,\"models\":["
                        + "{\"id\":\"qwen3.8-flash\",\"supportsTools\":true,\"supportsVision\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}]}"),
                "https://openrouter.ai/api/v1"));
        assertFalse(f.isAvailableModel("qwen/qwen3.7-flash"));
        assertTrue(f.isAvailableModel("qwen3.8-flash"));
        assertEquals("qwen3.8-flash", f.adaptPlatformRoute(picked("qwen/qwen3.7-flash"), false).effectiveModelId());
    }

    private static SmartModelRouter.RouteDecision picked(String id) {
        return new SmartModelRouter.RouteDecision(id, id, id, SmartModelRouter.Tier.BALANCED, "medium", false);
    }

    @Test
    @DisplayName("intl 每个请求：zdr、data_collection=deny、按模型 only、ignore 大陆主机（流式对话路径）")
    void intlStreamingRequestsCarryTheFullProviderPolicy() throws Exception {
        assertTrue(factory.intlPlatform());
        assertIntlPolicy(provider(factory.providerRoutingFor("deepseek/deepseek-v4-pro")), List.of("DeepInfra", "Azure"));
        assertIntlPolicy(provider(factory.providerRoutingFor("moonshotai/kimi-k3")),
                List.of("Together", "Fireworks", "Amazon Bedrock", "Nebius", "DeepInfra", "Parasail", "BaseTen"));
        assertIntlPolicy(provider(factory.providerRoutingFor("x-ai/grok-4.3")), List.of("xAI"));
        // a model without an allow-list still gets zdr + deny + ignore
        JsonNode other = provider(factory.providerRoutingFor("z-ai/glm-5.2"));
        assertTrue(other.path("zdr").asBoolean());
        assertEquals("deny", other.path("data_collection").asText());
        assertEquals(IGNORED_HOSTS, strings(other.path("ignore")));

        OpenRouterStreamingChatModel stream = (OpenRouterStreamingChatModel) PlatformAiUserScope.call(7L,
                () -> factory.getStreamingChatModel("deepseek/deepseek-v4-pro"));
        assertIntlPolicy(provider(stream.providerRouting()), List.of("DeepInfra", "Azure"));
    }

    @Test
    @DisplayName("intl 后台非流式调用（V4 Pro 不在 zdr-models）也带完整策略")
    void intlBackgroundCallsCarryThePolicy() throws Exception {
        ChatLanguageModel model = PlatformAiUserScope.call(7L, () -> factory.getChatModel("deepseek/deepseek-v4-pro"));
        ChatLanguageModel inner = DsmlSafeChatModel.unwrap(model);
        assertInstanceOf(StreamBackedChatModel.class, inner, "intl background calls must go through the routed transport");
        assertIntlPolicy(provider(((StreamBackedChatModel) inner).delegate().providerRouting()), List.of("DeepInfra", "Azure"));
    }

    @Test
    @DisplayName("intl 辅助调用（标题/记忆/建议）改用 DeepSeek V4 Flash，并带 DeepInfra/Azure + zdr + ignore；不是 qwen")
    void intlHelpersUseCompliantHelperModel() throws Exception {
        assertEquals("deepseek/deepseek-v4-flash", factory.helperModelId("deepseek/deepseek-v4-pro"));
        assertEquals("deepseek/deepseek-v4-flash", factory.helperModelId("moonshotai/kimi-k3"));
        ChatLanguageModel aux = PlatformAiUserScope.call(7L, () -> factory.getAuxChatModel());
        ChatLanguageModel inner = DsmlSafeChatModel.unwrap(aux);
        assertInstanceOf(StreamBackedChatModel.class, inner);
        OpenRouterStreamingChatModel delegate = ((StreamBackedChatModel) inner).delegate();
        assertEquals("deepseek/deepseek-v4-flash", delegate.modelName());
        assertIntlPolicy(provider(delegate.providerRouting()), List.of("DeepInfra", "Azure"));
    }

    @Test
    @DisplayName("cn（百炼）不受影响：辅助模型照旧 qwen，请求不带 intl 策略")
    void domesticPlatformIsUnchanged() {
        when(channel.isBailian()).thenReturn(true);
        assertFalse(factory.intlPlatform());
        assertNull(factory.zdrHelperFor("deepseek/deepseek-v4-pro"));
        assertEquals(AllowedModels.QWEN_3_7_FLASH.getModelId(), factory.helperModelId("deepseek/deepseek-v4-pro"));
        assertNull(factory.providerRoutingFor("deepseek/deepseek-v4-pro"));
    }

    @Test
    @DisplayName("自备 Key（OPENROUTER）不受影响：请求不带 intl 策略")
    void byokIsUnchanged() {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        assertFalse(factory.intlPlatform());
        assertNull(factory.providerRoutingFor("deepseek/deepseek-v4-pro"));
    }

    @Test
    @DisplayName("shipped config (application.yml): GMICloud is in provider.ignore of the outgoing request, whatever the model")
    void shippedConfigExcludesGmiCloudInTheOutgoingRequest() throws Exception {
        var sources = new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("application", new org.springframework.core.io.ClassPathResource("application.yml"));
        List<String> shippedIgnore = new org.springframework.boot.context.properties.bind.Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(sources.get(0)))
                .bind("platform.intl.ignore-providers", org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                .get();
        assertTrue(shippedIgnore.contains("GMICloud"), shippedIgnore.toString());
        // the code default alone, not the yml pasted over it
        PlatformIntlProperties shipped = PlatformIntlProperties.defaults();
        assertEquals(shippedIgnore, shipped.ignore());

        java.util.concurrent.atomic.AtomicReference<String> sent = new java.util.concurrent.atomic.AtomicReference<>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            sent.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] reply = ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
            ChatModelFactory f = newFactory(url);
            f.setPlatformIntlPropertiesForTest(shipped);
            f.treatAsOpenRouterEndpointForTest(url);

            PlatformAiUserScope.call(7L, () -> f.getChatModel("deepseek/deepseek-v4-pro")).generate("hi");
            assertTrue(strings(json.readTree(sent.get()).path("provider").path("ignore")).contains("GMICloud"), sent.get());

            // a model that is not in the app's model table gets the same list
            assertFalse(AllowedModels.isAllowed("vendor/not-in-table"));
            assertTrue(strings(provider(f.providerRoutingFor("vendor/not-in-table")).path("ignore")).contains("GMICloud"));
        } finally {
            server.stop(0);
        }
    }

    // ---------------- transport ----------------

    @Test
    @DisplayName("换家重发保留 intl 的 ignore 名单，只追加刚失败的那家")
    void requeueKeepsTheNeverUseList() throws Exception {
        String body = OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}",
                factory.providerRoutingFor("moonshotai/kimi-k3"));
        JsonNode p = json.readTree(OpenRouterStreamingChatModel.withProviderRequeue(body, "Together", "latency")).path("provider");
        List<String> expected = new java.util.ArrayList<>(IGNORED_HOSTS);
        expected.add("Together");
        assertEquals(expected, strings(p.path("ignore")));
        assertTrue(p.path("zdr").asBoolean());
        assertEquals("deny", p.path("data_collection").asText());
    }

    @Test
    @DisplayName("ToS 403 识别：只认 403 + Terms Of Service")
    void providerTermsRefusalIsRecognised() {
        String body = "{\"error\":{\"message\":\"violation of provider Terms Of Service\",\"code\":403}}";
        assertTrue(LlmErrorClassifier.isProviderTermsRefusal(new dev.ai4j.openai4j.OpenAiHttpException(403, body)));
        assertTrue(LlmErrorClassifier.isProviderTermsRefusal(new RuntimeException("wrapped",
                new dev.ai4j.openai4j.OpenAiHttpException(403, body))));
        assertFalse(LlmErrorClassifier.isProviderTermsRefusal(new dev.ai4j.openai4j.OpenAiHttpException(403, "{\"error\":\"key disabled\"}")));
        assertFalse(LlmErrorClassifier.isProviderTermsRefusal(new dev.ai4j.openai4j.OpenAiHttpException(404, body)));
    }
}
