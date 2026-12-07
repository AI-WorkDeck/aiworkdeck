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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Patrol 2026-12-03 (dev-board#2027): on the China site the usage list showed "$0.01" per call while the
 * wallet and the chat line say ¥. TokenUsage.cost for the platform channel is the website's USD-equivalent
 * of the vendor cost, before the platform margin; the website charges cost × rate × margin in the site
 * currency. Rows carry that charged amount in the site currency; vendor estimates (BYOK) stay in USD.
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
        ReflectionTestUtils.setField(controller, "priceDisplayService", prices);
    }

    private static TokenUsage row(String cost, String source) {
        TokenUsage u = new TokenUsage();
        u.setUserId(7L);
        u.setModel("qwen3.8-max");
        u.setTotalTokens(21886);
        u.setCost(cost == null ? null : new BigDecimal(cost));
        u.setCostSource(source);
        u.setCreatedAt(LocalDateTime.of(2026, 12, 3, 11, 21));
        return u;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> recent() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class, CALLS_REAL_METHODS)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            Map<String, Object> data = (Map<String, Object>) controller.usage("s").get("data");
            return (List<Map<String, Object>>) ((Map<String, Object>) data.get("local")).get("recent");
        }
    }

    @Test
    @DisplayName("China site: a platform row shows the charged ¥ amount (cost × rate × margin, rounded up to the fen)")
    void platformRowCarriesTheChargedAmountInTheSiteCurrency() {
        when(usage.findByUserId(7L)).thenReturn(List.of(row("0.0042", PlatformUsageAccountant.SOURCE_PLATFORM)));
        when(prices.currentRate()).thenReturn(new ModelPriceDisplayService.ChargedRate("CNY", 7.3, 1.2, "reported", "default", null));

        Map<String, Object> r = recent().get(0);

        // 0.0042 × 7.3 × 1.2 = 0.0368 → ceil to 0.04 (the website settles per call in whole fen, rounding up)
        assertEquals(new BigDecimal("0.04"), r.get("chargedAmount"));
        assertEquals("CNY", r.get("chargedCurrency"));
        assertEquals(new BigDecimal("0.0042"), r.get("cost"), "the raw field keeps its meaning for older clients");
    }

    @Test
    @DisplayName("Without a known rate, or for BYOK estimates and unsettled rows, no charged amount is invented")
    void noRateOrNonPlatformRowsCarryNoChargedAmount() {
        when(usage.findByUserId(7L)).thenReturn(List.of(
                row("0.0042", PlatformUsageAccountant.SOURCE_ESTIMATE),
                row(null, PlatformUsageAccountant.SOURCE_PLATFORM)));
        when(prices.currentRate()).thenReturn(new ModelPriceDisplayService.ChargedRate("CNY", 7.3, 1.2, "reported", "default", null));
        for (Map<String, Object> r : recent()) assertFalse(r.containsKey("chargedAmount"), r.toString());

        when(usage.findByUserId(7L)).thenReturn(List.of(row("0.0042", PlatformUsageAccountant.SOURCE_PLATFORM)));
        when(prices.currentRate()).thenReturn(null);
        assertFalse(recent().get(0).containsKey("chargedAmount"));
    }
}
