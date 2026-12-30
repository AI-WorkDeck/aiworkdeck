// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.User;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.CrossBorderConsentService;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 可能离开中国内地的模型的单独同意（《个人信息保护法》第三十九条）：记录何时算数。
 *
 * <p>切到平台通道不再要求同意（dev-board#2650）：同意只在选用可能离开内地的模型时问一次，
 * 每次发送前由运行时闸把关（{@code CrossBorderConsentRuntimeGateTest}、{@code ModelProcessingPlaceTest}）。
 */
class CrossBorderConsentTest {

    private static final String KEY_AT = "ai.crossBorder.consentAt";
    private static final String KEY_VERSION = "ai.crossBorder.consentVersion";
    private static final String CURRENT_VERSION = CrossBorderConsentService.NOTICE_VERSION;

    private final Map<String, String> stored = new HashMap<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);

    /** 本机连着账户 acct-1、当前站点 cn。 */
    private CrossBorderConsentService consent() {
        when(settings.get(anyString(), any())).thenAnswer(inv -> stored.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { stored.putAll(inv.getArgument(0)); return null; }).when(settings).setMany(anyMap());
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("acct-1");
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        return new CrossBorderConsentService(settings, account, site);
    }

    private boolean stored(String at, String version, String account, String site) {
        stored.clear();
        stored.put(KEY_AT, at);
        stored.put(KEY_VERSION, version);
        if (account != null) { stored.put("ai.crossBorder.consentAccount", account); stored.put("ai.crossBorder.consentSite", site); }
        return consent().hasConsent();
    }

    @Test
    @DisplayName("没有记录就是没同意；告知改版、换账户、切站后旧同意不算")
    void onlyACurrentConsentOfThisAccountAndSiteCounts() {
        assertFalse(consent().hasConsent());
        assertTrue(stored("2026-12-30T10:00:00Z", CURRENT_VERSION, "acct-1", "cn"));
        assertFalse(stored("2026-11-01T10:00:00Z", "2026-10-29", "acct-1", "cn"), "旧版告知");
        assertFalse(stored("2026-12-30T10:00:00Z", CURRENT_VERSION, "acct-other", "cn"));
        assertFalse(stored("2026-12-30T10:00:00Z", CURRENT_VERSION, "acct-1", "intl"));
    }

    @Test
    @DisplayName("升级前的机器级同意：视为当前账户、当前站点的同意并补写")
    void legacyMachineConsentMigratesToCurrentAccountAndSite() {
        assertTrue(stored("2026-12-30T10:00:00Z", CURRENT_VERSION, null, null));
        assertEquals("acct-1", stored.get("ai.crossBorder.consentAccount"));
        assertEquals("cn", stored.get("ai.crossBorder.consentSite"));
    }

    @Test
    @DisplayName("没有同意也能切到平台通道，且不替用户记一份同意")
    void switchingToThePlatformNeedsNoConsent() {
        User admin = new User();
        admin.setId(1L);
        AdminConfigController.AiConfig ai = new AdminConfigController.AiConfig();
        ai.setActiveProvider("AWD_CLOUD");
        var request = new AdminConfigController.AdminConfigUpdateRequest();
        request.setAi(ai);
        CrossBorderConsentService consent = consent();
        var users = mock(com.checkba.repository.UserRepository.class);
        when(users.findById(1L)).thenReturn(java.util.Optional.of(admin));
        var access = mock(com.checkba.service.AdminAccessService.class);
        when(access.isAdmin(any())).thenReturn(true);
        var controller = new AdminConfigController(settings, users, mock(AiModelProperties.class), access,
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(com.checkba.service.ai.ChatModelFactory.class), consent);
        try (var auth = org.mockito.Mockito.mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            assertEquals(200, controller.updateAdminConfig("s", request).getStatusCode().value());
        }
        assertEquals("AWD_CLOUD", stored.get("ai.activeProvider"));
        assertFalse(consent.hasConsent());
    }

    @Test
    @DisplayName("保存设置：默认模型真的改了才记成「管理员选过」；旧客户端把原值原样送回来不算（dev-board#2989）")
    void onlyAChangedDefaultModelCountsAsChosen() {
        stored.put("ai.defaultModel", "moonshotai/kimi-k3");
        saveDefaultModel("moonshotai/kimi-k3");
        assertFalse(stored.containsKey("ai.defaultModel.chosen"));
        saveDefaultModel("deepseek/deepseek-v4-pro");
        assertEquals("deepseek/deepseek-v4-pro", stored.get("ai.defaultModel"));
        assertEquals("deepseek/deepseek-v4-pro", stored.get("ai.defaultModel.chosen"));
    }

    private void saveDefaultModel(String id) {
        User admin = new User();
        admin.setId(1L);
        AdminConfigController.AiConfig ai = new AdminConfigController.AiConfig();
        ai.setDefaultModel(id);
        var request = new AdminConfigController.AdminConfigUpdateRequest();
        request.setAi(ai);
        CrossBorderConsentService consent = consent();
        var users = mock(com.checkba.repository.UserRepository.class);
        when(users.findById(1L)).thenReturn(java.util.Optional.of(admin));
        var access = mock(com.checkba.service.AdminAccessService.class);
        when(access.isAdmin(any())).thenReturn(true);
        var models = mock(com.checkba.service.ai.ChatModelFactory.class);
        when(models.isSavableOfficialModel(anyString())).thenReturn(true);
        var controller = new AdminConfigController(settings, users, mock(AiModelProperties.class), access,
                new com.fasterxml.jackson.databind.ObjectMapper(), models, consent);
        try (var auth = org.mockito.Mockito.mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            assertEquals(200, controller.updateAdminConfig("s", request).getStatusCode().value());
        }
    }
}
