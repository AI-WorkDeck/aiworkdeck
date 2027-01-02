// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.service.ai.AllowedModels;
import com.checkba.config.AiModelProperties;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.NetworkRegionService;
import com.checkba.controller.AuthController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/ai/models} 的响应契约。
 *
 * <p><b>为什么现在才有这个测试</b>：{@code ChatModelFactoryTest} 里有一段注释声称
 * 「替代护栏在模型目录端点的测试里：它断言端点下发的清单等于 AllowedModels.availableIn(当前区域)」——
 * 而那个测试**根本不存在**，这个端点的契约此前零护栏。别再相信那条注释。
 *
 * <p>这里守三件事：清单等于当前区域可用集合、每条都带 vision 能力位、默认模型由工厂解析。
 */
class AiModelCatalogControllerTest {

    private java.util.function.Function<String, List<String>> efforts = id -> List.of();

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(AllowedModels.Region region) {
        NetworkRegionService regionService = mock(NetworkRegionService.class);
        when(regionService.effectiveRegion()).thenReturn(region);
        when(regionService.mode()).thenReturn("auto");
        when(regionService.detectionBasis()).thenReturn("测试固定值");

        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.effectiveModelSupportsVision(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> AllowedModels.supportsVision(inv.getArgument(0)));
        when(factory.resolveDefaultModel()).thenReturn(AllowedModels.DEEPSEEK_V4_FLASH.getModelId());
        when(factory.reasoningEfforts(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> efforts.apply(inv.getArgument(0)));

        // 鉴权是静态入口（AuthController.getUserIdFromSession），单测里桩掉它是本仓既有做法
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            ResponseEntity<?> response = new AiModelCatalogController(regionService, factory)
                    .listModels("session-ok");
            assertEquals(200, response.getStatusCode().value());
            return (Map<String, Object>) response.getBody();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> models(AllowedModels.Region region) {
        return (List<Map<String, Object>>) body(region).get("models");
    }

    @Test
    @DisplayName("清单必须逐条等于 AllowedModels.availableIn(当前区域)——境内出现国际模型，用户点了必然 403")
    void catalogEqualsAvailableInCurrentRegion() {
        for (AllowedModels.Region region : AllowedModels.Region.values()) {
            List<String> expected = AllowedModels.availableIn(AllowedModels.Region.INTERNATIONAL).stream()
                    .map(AllowedModels::getModelId).toList();
            List<String> actual = models(region).stream()
                    .map(m -> (String) m.get("id")).toList();
            assertEquals(expected, actual, region + " 下发的清单与白名单不一致");
        }
    }

    @Test
    @DisplayName("每条都必须带 vision 能力位——前端靠它在选模型那一刻提示，缺了只能自建模型表")
    void everyModelCarriesVisionFlag() {
        for (Map<String, Object> dto : models(AllowedModels.Region.INTERNATIONAL)) {
            Object vision = dto.get("vision");
            assertNotNull(vision, dto.get("id") + " 缺 vision 字段");
            assertTrue(vision instanceof Boolean, dto.get("id") + " 的 vision 必须是布尔");
            assertEquals(AllowedModels.fromId((String) dto.get("id")).isVision(), vision,
                    dto.get("id") + " 下发的 vision 与白名单不一致");
        }
    }

    @Test
    @DisplayName("vision 位真的有区分度：既有 true 也有 false，不是一个恒为真的摆设字段")
    void visionFlagIsDiscriminating() {
        List<Map<String, Object>> all = models(AllowedModels.Region.INTERNATIONAL);
        assertTrue(all.stream().anyMatch(m -> Boolean.TRUE.equals(m.get("vision"))),
                "一个支持视觉的模型都没有，图片直送这条路等于没做");
        assertTrue(all.stream().anyMatch(m -> Boolean.FALSE.equals(m.get("vision"))),
                "全部为 true 的话这个字段就没有消费者了——本仓的口径是没有消费者的字段不加");
    }

    @Test
    @DisplayName("defaultModel 必须由工厂解析下发，前端不许自己取清单第一条")
    void defaultModelComesFromFactory() {
        assertEquals(AllowedModels.DEEPSEEK_V4_FLASH.getModelId(),
                body(AllowedModels.Region.GLOBAL).get("defaultModel"));
    }

    @Test
    @DisplayName("efforts 只在带得上思考强度的模型上出现；问不出来也不连累整张清单")
    void reasoningLevelsOnlyWhereTheyCanBeSent() {
        String kimi = AllowedModels.KIMI_K3.getModelId(), broken = AllowedModels.DEEPSEEK_V4_FLASH.getModelId();
        efforts = id -> {
            if (id.equals(broken)) throw new IllegalStateException("no key");
            return id.equals(kimi) ? List.of("low", "medium", "high") : List.of();
        };
        List<Map<String, Object>> all = models(AllowedModels.Region.INTERNATIONAL);
        assertEquals(AllowedModels.availableIn(AllowedModels.Region.INTERNATIONAL).size(), all.size());
        for (Map<String, Object> dto : all) {
            assertEquals(dto.get("id").equals(kimi) ? List.of("low", "medium", "high") : null, dto.get("efforts"),
                    String.valueOf(dto.get("id")));
        }
    }

    @Test
    @DisplayName("未登录返回 401，不是静默给一个空清单")
    void unauthenticatedIsRejected() {
        NetworkRegionService regionService = mock(NetworkRegionService.class);
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.effectiveModelSupportsVision(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> AllowedModels.supportsVision(inv.getArgument(0)));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            ResponseEntity<?> response = new AiModelCatalogController(regionService, factory)
                    .listModels(null);
            assertEquals(401, response.getStatusCode().value());
        }
    }

    // ==================== 价格显示口径（dev-board#853）====================

    private static final ModelPriceDisplayService.ChargedRate CNY_RATE =
            new ModelPriceDisplayService.ChargedRate("CNY", 7.1, 1.2, "reported", "live", "2026-09-23T02:00:00Z");

    @SuppressWarnings("unchecked")
    private Map<String, Object> pricedBody(AiModelProperties.Provider provider, ModelPriceDisplayService priceService) {
        NetworkRegionService regionService = mock(NetworkRegionService.class);
        when(regionService.effectiveRegion()).thenReturn(AllowedModels.Region.INTERNATIONAL);
        when(regionService.mode()).thenReturn("auto");
        when(regionService.detectionBasis()).thenReturn("测试固定值");
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.effectiveModelSupportsVision(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> AllowedModels.supportsVision(inv.getArgument(0)));
        when(factory.resolveDefaultModel()).thenReturn(AllowedModels.DEEPSEEK_V4_FLASH.getModelId());
        when(factory.resolveTarget(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(false)))
                .thenAnswer(inv -> new ChatModelFactory.ResolvedTarget(provider, inv.getArgument(0)));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            ResponseEntity<?> response = new AiModelCatalogController(regionService, factory, priceService)
                    .listModels("session-ok");
            return (Map<String, Object>) response.getBody();
        }
    }

    private static ModelPriceDisplayService rateService(ModelPriceDisplayService.ChargedRate rate) {
        ModelPriceDisplayService svc = mock(ModelPriceDisplayService.class);
        when(svc.currentRate()).thenReturn(rate);
        return svc;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("平台通道 + 取到汇率：display 单价 = 美元标价 × 汇率 × 毛利乘数，口径标 charged")
    void platformChannelShowsChargedPrice() {
        Map<String, Object> body = pricedBody(AiModelProperties.Provider.AWD_CLOUD, rateService(CNY_RATE));
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("charged", pd.get("basis"));
        assertEquals("platform", pd.get("channel"));
        assertEquals("CNY", pd.get("currency"));
        assertEquals(8.52, (Double) pd.get("factor"), 1e-9);
        assertEquals("live", pd.get("rateSource"));
        assertEquals("2026-09-23T02:00:00Z", pd.get("rateUpdatedAt"));

        for (Map<String, Object> dto : (List<Map<String, Object>>) body.get("models")) {
            AllowedModels m = AllowedModels.fromId((String) dto.get("id"));
            AllowedModels.PriceTier first = m.getPriceTiers().get(0);
            assertEquals(first.inputPricePerM() * 7.1 * 1.2, (Double) dto.get("displayInputPerM"), 1e-6, m.name());
            assertEquals(first.outputPricePerM() * 7.1 * 1.2, (Double) dto.get("displayOutputPerM"), 1e-6, m.name());
            // 原有字段不删不改名：仍是厂商美元标价
            assertEquals(first.inputPricePerM(), dto.get("inputPricePerM"));
            assertEquals(first.outputPricePerM(), dto.get("outputPricePerM"));
            assertEquals(m.priceLevel(), dto.get("priceLevel"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("平台通道但取不到汇率：退回美元标价，factor=1，不编造")
    void platformWithoutRateFallsBackToList() {
        Map<String, Object> body = pricedBody(AiModelProperties.Provider.AWD_CLOUD, rateService(null));
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("list", pd.get("basis"));
        assertEquals("platform", pd.get("channel"));
        assertEquals("USD", pd.get("currency"));
        assertEquals(1.0, pd.get("factor"));
        assertNull(pd.get("rateUpdatedAt"));
        for (Map<String, Object> dto : (List<Map<String, Object>>) body.get("models")) {
            assertEquals(dto.get("inputPricePerM"), dto.get("displayInputPerM"));
            assertEquals(dto.get("outputPricePerM"), dto.get("displayOutputPerM"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("自备 Key：用户按标价直接付给 OpenRouter，不许乘平台汇率，也不去问官网")
    void byokNeverUsesPlatformRate() {
        ModelPriceDisplayService svc = rateService(CNY_RATE);
        Map<String, Object> body = pricedBody(AiModelProperties.Provider.OPENROUTER, svc);
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("list", pd.get("basis"));
        assertEquals("byok", pd.get("channel"));
        verify(svc, never()).currentRate();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("旧构造器（无价格服务）照常可用：一律标价口径，每条仍带 priceLevel")
    void legacyConstructorStillServesList() {
        Map<String, Object> body = body(AllowedModels.Region.GLOBAL);
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("list", pd.get("basis"));
        for (Map<String, Object> dto : (List<Map<String, Object>>) body.get("models")) {
            Object level = dto.get("priceLevel");
            assertTrue(level instanceof Integer && (Integer) level >= 1 && (Integer) level <= AllowedModels.PRICE_LEVEL_COUNT,
                    dto.get("id") + " 的 priceLevel 越界: " + level);
        }
    }
    @Test
    @SuppressWarnings("unchecked")
    void unresolvedBillingRouteDoesNotClaimLocalFreeUsage() {
        NetworkRegionService region = mock(NetworkRegionService.class);
        when(region.effectiveRegion()).thenReturn(AllowedModels.Region.INTERNATIONAL);
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.resolveTarget(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(false)))
                .thenThrow(new IllegalStateException("route unavailable"));
        ModelPriceDisplayService price = rateService(CNY_RATE);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            Map<String, Object> response = (Map<String, Object>) new AiModelCatalogController(region, factory, price)
                    .listModels("session-ok").getBody();
            Map<String, Object> display = (Map<String, Object>) response.get("priceDisplay");
            assertEquals("unknown", display.get("channel"));
            assertEquals("list", display.get("basis"));
            verify(price, never()).currentRate();
        }
    }

    @Test
    void implicitLocalDefaultDoesNotDisableCloudModelVision() {
        assertRoutedCatalogVision(false, false);
    }

    @Test
    void explicitLocalChoiceKeepsImagesLocal() {
        assertRoutedCatalogVision(true, false);
    }

    @Test
    void freshInternationalDesktopShowsUsdAndKimiVision() {
        assertRoutedCatalogVision(false, true);
    }

    @SuppressWarnings("unchecked")
    private void assertRoutedCatalogVision(boolean explicitLocal, boolean desktop) {
        AiModelProperties properties = new AiModelProperties();
        properties.setProvider(AiModelProperties.Provider.OLLAMA);
        com.checkba.service.SystemSettingService settings = mock(com.checkba.service.SystemSettingService.class);
        when(settings.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(1));
        if (explicitLocal) when(settings.get("ai.activeProvider", null)).thenReturn("OLLAMA");
        ChatModelFactory factory = new ChatModelFactory(properties, settings, null, null, null,
                new com.checkba.service.ai.AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()), null);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "localMode", desktop);
        NetworkRegionService region = mock(NetworkRegionService.class);
        when(region.effectiveRegion()).thenReturn(AllowedModels.Region.INTERNATIONAL);
        ModelPriceDisplayService price = rateService(new ModelPriceDisplayService.ChargedRate(
                "USD", 1, 1.2, "reported", "live", "2026-10-29T00:00:00Z"));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            Map<String, Object> response = (Map<String, Object>) new AiModelCatalogController(region, factory, price)
                    .listModels("session-ok").getBody();
            List<Map<String, Object>> rows = (List<Map<String, Object>>) response.get("models");
            for (Map<String, Object> row : rows) {
                String id = (String) row.get("id");
                assertEquals(factory.effectiveModelSupportsVision(id), row.get("vision"), id);
            }
            Map<String, Object> qwen = rows.stream()
                    .filter(row -> AllowedModels.QWEN_3_8_MAX.getModelId().equals(row.get("id")))
                    .findFirst().orElseThrow();
            assertEquals(List.of("qwen/qwen3.8-max"), qwen.get("aliases"));
            Map<String, Object> kimi = rows.stream().filter(row -> "moonshotai/kimi-k3".equals(row.get("id")))
                    .findFirst().orElseThrow();
            assertEquals(!explicitLocal, kimi.get("vision"));
            Map<String, Object> latestKimi = rows.stream()
                    .filter(row -> "moonshotai/kimi-k3.1-pro".equals(row.get("id"))).findFirst().orElseThrow();
            assertEquals(!explicitLocal, latestKimi.get("vision"));
            if (desktop) {
                Map<String, Object> display = (Map<String, Object>) response.get("priceDisplay");
                assertEquals("USD", display.get("currency"));
                assertEquals("charged", display.get("basis"));
                assertEquals("platform", display.get("channel"));
            } else {
                Map<String, Object> display = (Map<String, Object>) response.get("priceDisplay");
                assertEquals(explicitLocal ? "local" : "byok", display.get("channel"));
                assertEquals("list", display.get("basis"));
                verify(price, never()).currentRate();
            }
        }
    }


    /** A monthly plan has no unit price; the channel stays "byok", which released clients use to tell it from official AI. */
    @Test
    @SuppressWarnings("unchecked")
    void anOwnAccountSaysWhetherItIsAMonthlyPlan() {
        for (boolean plan : new boolean[]{true, false}) {
            ChatModelFactory factory = mock(ChatModelFactory.class);
            when(factory.usesOwnAccount()).thenReturn(true);
            when(factory.ownAccountIsPlan()).thenReturn(plan);
            when(factory.ownAccountModels()).thenReturn(List.of());
            try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
                auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
                Map<String, Object> body = (Map<String, Object>) new AiModelCatalogController(
                        mock(NetworkRegionService.class), factory, mock(ModelPriceDisplayService.class))
                        .listModels("session-ok").getBody();
                Map<String, Object> price = (Map<String, Object>) body.get("priceDisplay");
                assertEquals(plan, price.get("plan"));
                assertEquals("byok", price.get("channel"));
            }
        }
    }

    /**
     * dev-board#2027: the China-site catalogue is priced in CNY by the vendor; the footnote said
     * "vendor USD list price × exchange rate 1.00". The endpoint now says what the list currency is.
     */
    @SuppressWarnings("unchecked")
    @Test
    void chinaSiteCatalogueDeclaresItsCnyListPrice() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.usesProviderCatalog()).thenReturn(true);
        when(factory.resolveMainModel()).thenReturn("qwen3.8-max");
        when(factory.platformCatalog()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog(
                "bailian", "CNY", "qwen3.8-max", 1.2, List.of(new com.checkba.service.ai.PlatformModelCatalog.Model(
                        "qwen3.8-max", "Qwen3.8-Max", "Alibaba Cloud", 262_144, 32_768, true, true, 12, 36, false),
                        new com.checkba.service.ai.PlatformModelCatalog.Model(
                                "qwen4-max", "Qwen4-Max", "Alibaba Cloud", 1_000_000, 131_072, true, true, 10, 30, false, "long_files"))));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            ResponseEntity<?> response = new AiModelCatalogController(mock(NetworkRegionService.class), factory)
                    .listModels("session-ok");
            Map<String, Object> pd = (Map<String, Object>) ((Map<String, Object>) response.getBody()).get("priceDisplay");
            assertEquals("CNY", pd.get("listCurrency"));
            assertEquals("CNY", pd.get("currency"));
            assertEquals(1.2, ((Number) pd.get("marginMultiplier")).doubleValue(), 1e-9);
            Map<String, Object> model = ((List<Map<String, Object>>) ((Map<String, Object>) response.getBody()).get("models")).get(0);
            assertEquals(14.4, ((Number) model.get("displayInputPerM")).doubleValue(), 1e-9);
            assertFalse(model.containsKey("note"));
            Map<String, Object> noted = ((List<Map<String, Object>>) ((Map<String, Object>) response.getBody()).get("models")).get(1);
            assertEquals("long_files", noted.get("note"));
            assertEquals(12.0, ((Number) noted.get("displayInputPerM")).doubleValue(), 1e-9);
        }
    }

    /** The default shown is the model a question without a choice runs on, not the stored or old default (dev-board#2989). */
    @Test
    void platformCatalogueNamesTheModelThatAnswersAsDefault() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.usesProviderCatalog()).thenReturn(true);
        when(factory.resolveDefaultModel()).thenReturn("deepseek/deepseek-v4-pro");
        when(factory.resolveMainModel()).thenReturn("anthropic/claude-opus-5.5");
        when(factory.platformCatalog()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog(
                "openrouter", "USD", "deepseek/deepseek-v4-pro", 1.2,
                List.of(priced("deepseek/deepseek-v4-pro", 1.91, 3.83, true), priced("anthropic/claude-opus-5.5", 4, 20, true))));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            var body = (Map<?, ?>) new AiModelCatalogController(mock(NetworkRegionService.class), factory).listModels("session-ok").getBody();
            assertEquals("anthropic/claude-opus-5.5", body.get("defaultModel"));
        }
    }

    private static com.checkba.service.ai.PlatformModelCatalog.Model priced(String id, double in, double out, boolean known) {
        return new com.checkba.service.ai.PlatformModelCatalog.Model(id, id, "V", 1000, 100, true, true, in, out, false, known);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> platformModels(String provider, String currency, double margin, ModelPriceDisplayService price,
                                                      com.checkba.service.ai.PlatformModelCatalog.Model... models) {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.usesProviderCatalog()).thenReturn(true);
        when(factory.platformCatalog()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog(
                provider, currency, models[0].id(), margin, List.of(models)));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            return (Map<String, Object>) new AiModelCatalogController(mock(NetworkRegionService.class), factory, price)
                    .listModels("session-ok").getBody();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("国际站普通账户：核实价与参考价都 × 加价，并标明是哪一种")
    void standardAndReferencePricesAreTold() {
        Map<String, Object> body = platformModels("openrouter", "USD", 1, rateService(new ModelPriceDisplayService.ChargedRate(
                "USD", 1, 1.2, "reported", "live", null)), priced("moonshotai/kimi-k3", 3, 15, true), priced("x/unverified", 0.1, 0.2, false));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("models");
        assertEquals(3.6, ((Number) rows.get(0).get("displayInputPerM")).doubleValue(), 1e-9);
        assertEquals(18.0, ((Number) rows.get(0).get("displayOutputPerM")).doubleValue(), 1e-9);
        assertEquals(4, rows.get(0).get("priceLevel"));
        assertEquals("x/unverified", rows.get(1).get("id"));
        assertEquals("standard", rows.get(0).get("priceBasis"));
        assertEquals("reference", rows.get(1).get("priceBasis"));
        assertEquals(0.12, ((Number) rows.get(1).get("displayInputPerM")).doubleValue(), 1e-9);
        assertEquals(0.24, ((Number) rows.get(1).get("displayOutputPerM")).doubleValue(), 1e-9);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("Claude 写缓存按输入价 1.25 倍收：显示的输入价按最贵的算，不低于实收；原始牌价与档位不变")
    void claudeInputIsShownWithTheCacheWritePrice() {
        Map<String, Object> body = platformModels("openrouter", "USD", 1, rateService(new ModelPriceDisplayService.ChargedRate(
                "USD", 1, 1.2, "reported", "live", null)), priced("anthropic/claude-opus-5.5", 4, 20, true));
        Map<String, Object> opus = ((List<Map<String, Object>>) body.get("models")).get(0);
        assertEquals(6.0, ((Number) opus.get("displayInputPerM")).doubleValue(), 1e-9);
        assertEquals(24.0, ((Number) opus.get("displayOutputPerM")).doubleValue(), 1e-9);
        assertEquals(4.0, ((Number) opus.get("inputPricePerM")).doubleValue(), 1e-9);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("加价读不到时金额不含加价：照样显示，但标成参考价，不冒充实付价")
    void withoutTheChargedRateEveryPriceIsAReference() {
        for (ModelPriceDisplayService price : new ModelPriceDisplayService[]{null, rateService(null)}) {
            Map<String, Object> body = platformModels("openrouter", "USD", 1, price, priced("moonshotai/kimi-k3", 3.3, 16.5, true));
            Map<String, Object> row = ((List<Map<String, Object>>) body.get("models")).get(0);
            assertEquals("reference", row.get("priceBasis"));
            assertEquals(3.3, ((Number) row.get("inputPricePerM")).doubleValue(), 1e-9);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("国际站律所账户：官网下发的美元价目按美元显示与分档")
    void firmAccountOnTheInternationalSiteIsInDollars() {
        Map<String, Object> body = platformModels("bailian", "USD", 1.2, null, priced("moonshotai/kimi-k3", 3, 15, true));
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("USD", pd.get("currency"));
        assertEquals("charged", pd.get("basis"));
        assertNull(pd.get("listCurrency"));
        Map<String, Object> kimi = ((List<Map<String, Object>>) body.get("models")).get(0);
        assertEquals(3.6, ((Number) kimi.get("displayInputPerM")).doubleValue(), 1e-9);
        assertEquals(4, kimi.get("priceLevel"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("国内站不变：人民币、价格、档位、顺序")
    void chinaSiteIsUnchanged() {
        Map<String, Object> body = platformModels("bailian", "CNY", 1.2, null, priced("b", 12, 36, true), priced("a", 1, 2, true), priced("c", 3, 15, true));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("models");
        assertEquals(List.of("b", "a", "c"), rows.stream().map(r -> r.get("id")).toList());
        assertEquals(List.of(3, 1, 2), rows.stream().map(r -> r.get("priceLevel")).toList());
        assertEquals(List.of(14.4, 1.2, 3.6), rows.stream().map(r -> r.get("displayInputPerM")).toList());
        assertEquals(List.of(12.0, 1.0, 3.0), rows.stream().map(r -> r.get("inputPricePerM")).toList());
        Map<String, Object> pd = (Map<String, Object>) body.get("priceDisplay");
        assertEquals("CNY", pd.get("currency"));
        assertEquals("CNY", pd.get("listCurrency"));
        assertTrue(rows.stream().noneMatch(r -> r.containsKey("priceBasis")));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("国际站：官网清单里没有的不显示，安全留存的带提示键；网关自己的提示键优先")
    void theWebsitesListDecidesAndGivesTheNote() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        var offered = new com.checkba.service.ai.PlatformOfferedModels.Offer(Map.of("google/gemini-3.6-pro", "safety_retention", "a", ""));
        when(factory.usesProviderCatalog()).thenReturn(true);
        when(factory.offeredForMenu()).thenReturn(offered);
        when(factory.regionHiddenVendors()).thenReturn(List.of("anthropic"));
        when(factory.platformCatalog()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog("openrouter", "USD", "a", 1,
                List.of(priced("google/gemini-3.6-pro", 1, 2, true), priced("gone", 1, 2, true), priced("a", 1, 2, true))));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            Map<String, Object> body = (Map<String, Object>) new AiModelCatalogController(mock(NetworkRegionService.class), factory, null)
                    .listModels("session-ok").getBody();
            List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("models");
            assertEquals(List.of("google/gemini-3.6-pro", "a"), rows.stream().map(r -> r.get("id")).toList());
            assertEquals("safety_retention", rows.get(0).get("note"));
            assertFalse(rows.get(1).containsKey("note"));
            assertEquals(List.of(), body.get("regionHiddenVendors"), "nothing hidden for the region");
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("平台通道不提供的模型不进列表，其余顺序不变")
    void modelsThatAreNotOfferedAreLeftOut() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.usesProviderCatalog()).thenReturn(true);
        when(factory.notOffered("qwen/qwen3.7-flash")).thenReturn(true);
        when(factory.platformCatalog()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog("openrouter", "USD", "a", 1,
                List.of(priced("b", 1, 2, true), priced("qwen/qwen3.7-flash", 1, 2, true), priced("a", 1, 2, true))));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session-ok")).thenReturn(1L);
            Map<String, Object> body = (Map<String, Object>) new AiModelCatalogController(mock(NetworkRegionService.class), factory, null)
                    .listModels("session-ok").getBody();
            assertEquals(List.of("b", "a"), ((List<Map<String, Object>>) body.get("models")).stream().map(r -> r.get("id")).toList());
        }
    }
}
