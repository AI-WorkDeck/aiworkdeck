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

        // the list cannot be read: the approved hosts' price on the international site, the built-in table elsewhere
        String k3 = com.checkba.service.ai.AllowedModels.KIMI_K3.getModelId();
        double builtIn = com.checkba.service.ai.AllowedModels.KIMI_K3.getPriceTiers().get(0).inputPricePerM();
        when(catalog.model(k3)).thenThrow(new IllegalStateException("unavailable"));
        assertEquals(builtIn, service.pricePerMillion(k3, 1000)[0]);
        when(catalog.international()).thenReturn(true);
        assertArrayEquals(new double[]{3.3, 16.5}, service.pricePerMillion(k3, 1000));

        // own key: the built-in table, not the platform's price
        when(usage.isPlatformChannel()).thenReturn(false);
        String kimi = com.checkba.service.ai.AllowedModels.KIMI_K3.getModelId();
        org.mockito.Mockito.doReturn(model(kimi, true)).when(catalog).model(kimi);
        assertEquals(com.checkba.service.ai.AllowedModels.KIMI_K3.getPriceTiers().get(0).inputPricePerM(),
                service.pricePerMillion(kimi, 1000)[0]);
    }
}
