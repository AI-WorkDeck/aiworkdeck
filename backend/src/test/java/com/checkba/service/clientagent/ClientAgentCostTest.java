// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.PlatformAiKey;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.PlatformModelCatalog;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** The estimate may only be too high and is never zero (dev-board#3010). */
class ClientAgentCostTest {
    PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
    PlatformAiKeyRepository keys = mock(PlatformAiKeyRepository.class);
    AccountService account = mock(AccountService.class);
    ClientAgentCost cost = new ClientAgentCost(catalog, keys, account);

    void catalog(String currency, double margin, double in, double out, boolean tiered, boolean known) {
        when(catalog.current()).thenReturn(new PlatformModelCatalog.Catalog("x", currency, "m", margin, List.of(
                new PlatformModelCatalog.Model("m", "M", "v", 100_000, 8_000, true, false, in, out, tiered, known))));
    }

    void key(Double margin, Double rate) {
        PlatformAiKey k = new PlatformAiKey(); k.setMarginMultiplier(margin); k.setExchangeRate(rate);
        when(keys.findByUserId(7L)).thenReturn(Optional.of(k));
    }

    @Test
    void theHigherOfTheTwoMarginsAndTheSitesCurrency() {
        when(account.domesticAiPlatform()).thenReturn(true);
        catalog("CNY", 1.3, 2, 8, false, true); key(1.5, 7.0);
        assertEquals(1000 * 3 + 100 * 12, cost.price(7L, "m").micros(1000, 100));
        catalog("USD", 1.6, 2, 8, false, true);
        assertEquals(Math.round((1000 * 2 + 100 * 8) * 7 * 1.6), cost.price(7L, "m").micros(1000, 100), "dollar prices at the lawyer's rate");
        assertEquals("CNY", cost.currency());
        when(account.domesticAiPlatform()).thenReturn(false);
        assertEquals("USD", cost.currency());
    }

    @Test
    void whateverIsMissingCountsAtTheHighestValue() {
        long highest = (long) Math.ceil(1000 * ClientAgentCost.HIGHEST_INPUT + 100 * ClientAgentCost.HIGHEST_OUTPUT);
        assertTrue(highest > 0);
        catalog("USD", 1, 2, 8, false, true);
        assertEquals((1000 * 2 + 100 * 8) * 2, cost.price(7L, "m").micros(1000, 100), "no margin known");
        assertTrue(cost.price(7L, "another").micros(1000, 100) >= highest, "not in the list");
        catalog("USD", 1, 0, 0, false, false);
        assertTrue(cost.price(7L, "m").micros(1000, 100) >= highest, "listed without a price");
        when(catalog.current()).thenThrow(new IllegalStateException("offline"));
        assertTrue(cost.price(7L, "m").micros(1000, 100) >= highest);
        assertTrue(cost.price(7L, "m").micros(0, 0) > 0);
    }

    @Test
    void aLongInputWithStepPricesCountsAtTheDearestStep() {
        catalog("USD", 1, 2, 8, true, true); key(1.0, null);
        var price = cost.price(7L, "m");
        assertEquals(ClientAgentCost.FIRST_TIER_TOKENS * 2L, price.micros(ClientAgentCost.FIRST_TIER_TOKENS, 0));
        assertEquals((ClientAgentCost.FIRST_TIER_TOKENS + 1) * 2L * 4, price.micros(ClientAgentCost.FIRST_TIER_TOKENS + 1, 0));
    }

    @Test
    void theMonthTurnsAtMidnightOfTheSite() {
        when(account.domesticAiPlatform()).thenReturn(true);
        assertEquals("2026-12", cost.month(Instant.parse("2026-12-31T15:59:59Z")));
        assertEquals("2027-01", cost.month(Instant.parse("2026-12-31T16:00:00Z")));
        when(account.domesticAiPlatform()).thenReturn(false);
        assertEquals("2026-12", cost.month(Instant.parse("2026-12-31T16:00:00Z")));
    }
}
