// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.mobile.RemoteDeviceService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DesktopKeepAwakeControllerTest {
    private final RemoteDeviceService remote = mock(RemoteDeviceService.class);
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void onlyTheDesktopShellMayAsk() {
        for (String configured : new String[]{null, "", "expected-token"}) {
            var controller = new DesktopKeepAwakeController(remote, runs::get, configured);
            for (String provided : new String[]{null, "", "wrong-token"}) {
                assertEquals(403, controller.keepAwake(provided).getStatusCode().value());
            }
        }
        verifyNoInteractions(remote);
    }

    @Test
    void holdsAlwaysWhenOnAndOnlyDuringAnAnswerWhenAuto() {
        var controller = new DesktopKeepAwakeController(remote, runs::get, "owned-child");
        Object[][] cases = {{"off", 0, false}, {"off", 1, false}, {"auto", 0, false}, {"auto", 1, true}, {"on", 0, true}};
        for (Object[] c : cases) {
            when(remote.keepAwake()).thenReturn((String) c[0]);
            runs.set((int) c[1]);
            assertEquals(Map.of("mode", c[0], "hold", c[2]), controller.keepAwake("owned-child").getBody());
        }
    }
}
