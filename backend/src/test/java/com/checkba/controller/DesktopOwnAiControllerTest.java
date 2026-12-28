// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DesktopOwnAiControllerTest {
    private static final String KEY = "sk-test-SECRET";
    private final OwnAiAccounts accounts = new OwnAiAccounts();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final DesktopOwnAiController controller = new DesktopOwnAiController(accounts, settings, "owned-child");

    private void stored(String key) {
        when(settings.get(eq(ChatModelFactory.SETTING_OPENROUTER_API_KEY), any())).thenReturn(key);
    }

    @Test
    void everyRouteRejectsMissingUnconfiguredAndWrongTokens() {
        for (String configured : new String[]{null, "", "expected-token"}) {
            var guarded = new DesktopOwnAiController(accounts, settings, configured);
            for (String provided : new String[]{null, "", "wrong-token"}) {
                assertEquals(403, guarded.replace(provided, new DesktopOwnAiController.AccountsRequest(Map.of())).getStatusCode().value());
                var legacy = guarded.legacyKey(provided);
                assertEquals(403, legacy.getStatusCode().value());
                assertNull(legacy.getBody());
                assertEquals(403, guarded.clearLegacyKey(provided, new DesktopOwnAiController.LegacyKey(KEY, "")).getStatusCode().value());
            }
        }
        assertFalse(accounts.received());
        verifyNoInteractions(settings);
    }

    @Test
    void eachHandOverReplacesTheWholeSetAndStaysOutOfSettings() throws Exception {
        assertFalse(accounts.received());
        var request = new ObjectMapper().readValue(
                "{\"accounts\":{\"deepseek\":{\"apiKey\":\"" + KEY + "\"},\"custom\":{\"apiKey\":\"k\",\"baseUrl\":\"http://127.0.0.1:1/v1\"}}}",
                DesktopOwnAiController.AccountsRequest.class);
        assertEquals(204, controller.replace("owned-child", request).getStatusCode().value());
        assertEquals(KEY, accounts.find("deepseek").orElseThrow().apiKey());
        assertEquals("http://127.0.0.1:1/v1", accounts.find("custom").orElseThrow().baseUrl());
        assertFalse(request.toString().contains(KEY));
        assertFalse(accounts.find("deepseek").toString().contains(KEY));

        controller.replace("owned-child", new DesktopOwnAiController.AccountsRequest(Map.of()));
        assertTrue(accounts.received());
        assertTrue(accounts.find("deepseek").isEmpty());
        verifyNoInteractions(settings);
    }

    @Test
    void oldKeyIsClearedOnlyWhileItIsStillTheOneThatWasMoved() {
        stored(KEY);
        assertEquals(KEY, controller.legacyKey("owned-child").getBody().apiKey());
        assertEquals(409, controller.clearLegacyKey("owned-child", new DesktopOwnAiController.LegacyKey("other", "")).getStatusCode().value());
        verify(settings, never()).set(any(), any());
        assertEquals(204, controller.clearLegacyKey("owned-child", new DesktopOwnAiController.LegacyKey(KEY, "")).getStatusCode().value());
        verify(settings).set(ChatModelFactory.SETTING_OPENROUTER_API_KEY, "");
    }

    @Test
    void noOldKeyMeansNothingToClear() {
        stored(null);
        assertEquals("", controller.legacyKey("owned-child").getBody().apiKey());
        assertEquals(409, controller.clearLegacyKey("owned-child", new DesktopOwnAiController.LegacyKey("", "")).getStatusCode().value());
        verify(settings, never()).set(any(), any());
    }
}
