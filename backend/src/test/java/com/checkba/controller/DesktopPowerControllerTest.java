// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.mobile.MobileRelayClientService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class DesktopPowerControllerTest {
    @Test
    void onlyTheOwningShellCanReportWake() {
        var relay = mock(MobileRelayClientService.class);
        for (String configured : new String[]{null, "", "expected-token"}) {
            for (String provided : new String[]{null, "", "wrong-token"}) {
                assertEquals(403, new DesktopPowerController(relay, configured).resumed(provided).getStatusCode().value());
            }
        }
        verifyNoInteractions(relay);

        assertEquals(204, new DesktopPowerController(relay, "expected-token").resumed("expected-token")
                .getStatusCode().value());
        verify(relay).reconnectAfterWake();
    }
}
