// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import com.checkba.service.ai.PlatformModelCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Estimate before a batch extraction: the same numbers the model list shows (dev-board#2835). */
class ExtractionCostPriceTest {

    private static PlatformModelCatalog.Model model(String id, boolean known) {
        return new PlatformModelCatalog.Model(id, id, "V", 1000, 100, true, false, 3, 15, false, known);
    }

    @Test
    @DisplayName("预估与模型列表同一组数：没有批准主机的模型按公开标价；完全没有价时是 null，不是 0")
    void theEstimateUsesTheShownPrice() {
        PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
        when(catalog.international()).thenReturn(true);
        when(catalog.model("a/known")).thenReturn(model("a/known", true));
        when(catalog.model("a/unverified")).thenReturn(model("a/unverified", false));
        com.checkba.service.ai.TokenUsageService usage = mock(com.checkba.service.ai.TokenUsageService.class);
        when(usage.isPlatformChannel()).thenReturn(true);
        ExtractionCostService service = new ExtractionCostService(usage, null, null);
        service.setCatalog(catalog);
        ExtractionCostService.Rate rate = new ExtractionCostService.Rate("platform", "USD", 1.2);
        assertEquals(360, service.estimateCents("a/known", 1_000_000, 0, 1000, rate).doubleValue(), 1e-9);
        assertEquals(360, service.estimateCents("a/unverified", 1_000_000, 0, 1000, rate).doubleValue(), 1e-9);
        assertNull(service.estimateCents("a/nowhere", 1_000_000, 0, 1000, rate));

        // the list cannot be read: the approved hosts' price on the international site
        String k3 = com.checkba.service.ai.AllowedModels.KIMI_K3.getModelId();
        when(catalog.model(k3)).thenThrow(new IllegalStateException("unavailable"));
        assertArrayEquals(new double[]{3.3, 16.5}, service.pricePerMillion(k3, 1000));

        // own key: the built-in table, not the platform's price
        when(usage.isPlatformChannel()).thenReturn(false);
        String kimi = com.checkba.service.ai.AllowedModels.KIMI_K3.getModelId();
        org.mockito.Mockito.doReturn(model(kimi, true)).when(catalog).model(kimi);
        assertEquals(com.checkba.service.ai.AllowedModels.KIMI_K3.getPriceTiers().get(0).inputPricePerM(),
                service.pricePerMillion(kimi, 1000)[0]);
    }

    /** The real rate (exchange rate 7.1 x margin 1.2) and a China catalogue: 12 / 36 CNY per million, x 1.2. */
    private static ExtractionCostService china(PlatformModelCatalog catalog) {
        com.checkba.service.ai.TokenUsageService usage = mock(com.checkba.service.ai.TokenUsageService.class);
        when(usage.isPlatformChannel()).thenReturn(true);
        com.checkba.service.ai.ModelPriceDisplayService display = mock(com.checkba.service.ai.ModelPriceDisplayService.class);
        when(display.currentRate()).thenReturn(new com.checkba.service.ai.ModelPriceDisplayService.ChargedRate("CNY", 7.1, 1.2, "reported", "live", null));
        ExtractionCostService service = new ExtractionCostService(usage, null, null);
        service.setCatalog(catalog);
        service.setPriceDisplay(display);
        return service;
    }

    private static PlatformModelCatalog chinaCatalog(PlatformModelCatalog.Model... models) {
        PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
        java.util.List<PlatformModelCatalog.Model> list = java.util.List.of(models);
        when(catalog.current()).thenReturn(new PlatformModelCatalog.Catalog("bailian", "CNY", "qwen3.8-max", 1.2, list));
        when(catalog.model(org.mockito.ArgumentMatchers.anyString())).thenAnswer(inv ->
                list.stream().filter(m -> m.id().equals(inv.getArgument(0))).findFirst().orElse(null));
        return catalog;
    }

    @Test
    @DisplayName("国内平台：目录价已是人民币，只乘加价不再乘汇率（14,716 / 5,182 token → 43.58 分）")
    void theChinaEstimateDoesNotApplyTheExchangeRateTwice() {
        ExtractionCostService service = china(chinaCatalog(
                new PlatformModelCatalog.Model("qwen3.8-max", "Max", "Qwen", 1_000_000, 100, true, true, 12, 36, false, true)));
        ExtractionCostService.Rate rate = service.rate();
        assertEquals(8.52, rate.factor(), 1e-9);
        assertEquals(43.58, service.estimateCents("qwen3.8-max", 14_716, 5_182, 2_102, rate).doubleValue(), 0.005);
        // an amount in CNY is never labelled as another currency
        assertNull(service.estimateCents("qwen3.8-max", 14_716, 5_182, 2_102, new ExtractionCostService.Rate("platform", "USD", 1.0)));
    }

    @Test
    @DisplayName("dev-board#2863 走用户自己的 AI 账户：没有金额可报（有调用是 null，没有调用是 0）；自备 Key 照旧")
    void anOwnAccountHasNoAmount() {
        com.checkba.service.ai.TokenUsageService usage = mock(com.checkba.service.ai.TokenUsageService.class);
        com.checkba.repository.ExtractionRunUsageRepository links = mock(com.checkba.repository.ExtractionRunUsageRepository.class);
        com.checkba.service.ai.own.OwnAiRouting own = mock(com.checkba.service.ai.own.OwnAiRouting.class);
        ExtractionCostService service = new ExtractionCostService(usage, null, links);
        service.setOwnAi(own);
        String known = com.checkba.service.ai.AllowedModels.KIMI_K3.getModelId();   // has a built-in price
        assertEquals("byok", service.rate().channel());
        org.junit.jupiter.api.Assertions.assertNotNull(service.estimateCents(known, 1_000_000, 0, 1000, service.rate()));

        when(own.active()).thenReturn(true);
        assertEquals("own", service.rate().channel());
        assertNull(service.estimateCents(known, 1_000_000, 0, 1000, service.rate()));
        when(links.findByRunId("made-calls")).thenReturn(java.util.List.of(new com.checkba.model.entity.ExtractionRunUsage()));
        assertNull(service.settledCents("made-calls", service.rate(), null));
        assertEquals(0, service.settledCents("no-calls", service.rate(), null).signum());

        when(usage.isPlatformChannel()).thenReturn(true);   // official AI "just this once" is still charged by us
        assertEquals("platform", service.rate().channel());
    }

    @Test
    @DisplayName("国内平台：模型不在目录里、没有价、或目录读不到都是未知（null），不退回内置美元价")
    void theChinaEstimateIsUnknownWithoutACataloguePrice() {
        String flash = com.checkba.service.ai.AllowedModels.QWEN_3_7_FLASH.getModelId();
        PlatformModelCatalog catalog = chinaCatalog(
                new PlatformModelCatalog.Model("qwen3.8-max", "Max", "Qwen", 1_000_000, 100, true, true, 0, 0, false, true));
        ExtractionCostService service = china(catalog);
        assertNull(service.estimateCents(flash, 14_716, 5_182, 2_102, service.rate()));
        assertNull(service.estimateCents("qwen3.8-max", 14_716, 5_182, 2_102, service.rate()));
        when(catalog.current()).thenThrow(new IllegalStateException("unavailable"));
        when(catalog.model(flash)).thenThrow(new IllegalStateException("unavailable"));
        assertNull(service.estimateCents(flash, 14_716, 5_182, 2_102, service.rate()));
    }
}
