// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountSwitchCleanup;
import com.checkba.service.account.MachineAccountGuard;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformUsageAccountant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * GET /api/account/usage, local part: what the user reads must be what the wallet was charged, or say it is an
 * estimate (dev-board#2027 for the currency, billing check 2026-12-23 for the rest).
 */
class AccountControllerUsageCurrencyTest {

    private AccountController controller;
    private TokenUsageRepository usage;
    private ModelPriceDisplayService prices;

    @BeforeEach
    void setUp() {
        AuthController.registerLocalIdentityService(null);
        usage = mock(TokenUsageRepository.class);
        prices = mock(ModelPriceDisplayService.class);
        controller = new AccountController(mock(AccountService.class), mock(PlatformAiChannel.class),
                mock(AccountSwitchCleanup.class), usage, mock(MachineAccountGuard.class),
                mock(com.checkba.service.entitlement.EntitlementService.class),
                mock(com.checkba.service.team.TeamUsageSettings.class),
                mock(com.checkba.service.team.TeamUsageUploadService.class),
                mock(com.checkba.service.team.TeamSettingsCache.class),
                mock(com.checkba.service.account.AccountIdentitySync.class));
        com.checkba.service.ai.PlatformModelCatalog catalog = mock(com.checkba.service.ai.PlatformModelCatalog.class);
        when(catalog.current()).thenThrow(new IllegalStateException("no price list"));
        ReflectionTestUtils.setField(controller, "recentUsageService", new com.checkba.service.ai.RecentUsageService(
                mock(com.checkba.repository.PlatformTurnChargeRepository.class),
                mock(com.checkba.service.ai.TurnCostService.class), prices, catalog, mock(AccountService.class)));
        when(prices.currentRate()).thenReturn(
                new ModelPriceDisplayService.ChargedRate("USD", 1, 1.2, "reported", "default", null));
    }

    private static TokenUsage row(String cost, String providerCost, String source) {
        TokenUsage u = new TokenUsage();
        u.setUserId(7L);
        u.setModel("model-in-no-price-list");
        u.setPromptTokens(21000);
        u.setCompletionTokens(886);
        u.setTotalTokens(21886);
        u.setCost(cost == null ? null : new BigDecimal(cost));
        u.setProviderCost(providerCost == null ? null : new BigDecimal(providerCost));
        u.setCostSource(source);
        u.setCreatedAt(LocalDateTime.of(2026, 12, 3, 11, 21));
        return u;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> local(TokenUsage... rows) {
        when(usage.findByUserId(7L)).thenReturn(List.of(rows));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class, CALLS_REAL_METHODS)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            Map<String, Object> data = (Map<String, Object>) controller.usage("s").get("data");
            return (Map<String, Object>) data.get("local");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> first(Map<String, Object> local) {
        return ((List<Map<String, Object>>) local.get("recent")).get(0);
    }

    @Test
    @DisplayName("A row from 27 minutes ago is not pending any more: it says that no amount is available")
    void oldRowIsNeverPending() {
        assertEquals("unavailable", first(local(row(null, null, PlatformUsageAccountant.SOURCE_PLATFORM))).get("state"));
    }

    @Test
    @DisplayName("The row and the total carry the margin, are not rounded up to a cent, and are marked as an estimate")
    void amountsIncludeTheMarginAndAreMarkedAsEstimate() {
        // the stored cumulative difference (0.0329) also contains another device's spending; the call itself cost 0.0029
        Map<String, Object> local = local(row("0.0329", "0.0029", PlatformUsageAccountant.SOURCE_PLATFORM));
        Map<String, Object> r = first(local);

        assertEquals("estimate", r.get("state"));
        assertEquals(3480L, r.get("micros"), "0.0029 x 1.2 = 0.00348");
        assertEquals("USD", r.get("currency"));
        @SuppressWarnings("unchecked")
        Map<String, Object> total = ((List<Map<String, Object>>) local.get("platformTotals")).get(0);
        assertEquals(3480L, total.get("estimatedMicros"));
        assertEquals(0L, total.get("chargedMicros"));
        assertNull(local.get("platformCostUsd"), "the figure before margin is gone");
    }

    @Test
    @DisplayName("China site: the amount is in yuan (cost x rate x margin)")
    void siteCurrency() {
        when(prices.currentRate()).thenReturn(
                new ModelPriceDisplayService.ChargedRate("CNY", 7.3, 1.2, "reported", "default", null));
        Map<String, Object> r = first(local(row(null, "0.0042", PlatformUsageAccountant.SOURCE_PLATFORM)));
        assertEquals(36792L, r.get("micros"));
        assertEquals("CNY", r.get("currency"));
    }

    @Test
    @DisplayName("Own-key rows keep their local US dollar estimate and stay out of the platform total")
    void ownKeyRowsAreUnchanged() {
        Map<String, Object> local = local(row("0.0042", null, PlatformUsageAccountant.SOURCE_ESTIMATE));
        Map<String, Object> r = first(local);
        assertEquals(new BigDecimal("0.0042"), r.get("cost"));
        assertEquals("estimate", r.get("costSource"));
        assertNull(r.get("micros"));
        assertNotNull(local.get("platformTotals"));
        assertEquals(List.of(), local.get("platformTotals"));
        assertEquals("0.0042", local.get("estimatedCostUsd"));
    }

    @Test
    @DisplayName("Without a known rate no amount is invented")
    void noRateNoAmount() {
        when(prices.currentRate()).thenReturn(null);
        Map<String, Object> r = first(local(row("0.0042", "0.0042", PlatformUsageAccountant.SOURCE_PLATFORM)));
        assertEquals("unavailable", r.get("state"));
        assertNull(r.get("micros"));
    }
}
