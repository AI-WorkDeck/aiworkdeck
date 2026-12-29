// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobileAssistantOsivTest {
    @Test
    void modelCallsDoNotHoldConnectionsButQuickAccountReadsKeepOsiv() {
        var registry = new InterceptorRegistry();
        new OpenEntityManagerInViewConfig().addInterceptors(registry);
        List<?> interceptors = ReflectionTestUtils.invokeMethod(registry, "getInterceptors");
        var mapped = (MappedInterceptor) interceptors.get(0);
        assertFalse(matches(mapped, "/api/mobile/assistant/chat"));
        assertFalse(matches(mapped, "/api/mobile/assistant/snapshots"));
        for (String waiting : new String[]{"/api/mobile/assistants", "/api/mobile/assistants/1/chat", "/api/mobile/assignments/inbox",
                "/api/mobile/assignments/inbox/3/decision", "/api/mobile/assignments/relay/x/result", "/api/mobile/workbench/call"}) {
            assertFalse(matches(mapped, waiting), waiting + " waits for the desktop without a connection");
        }
        assertTrue(matches(mapped, "/api/mobile/assistant/status"));
        assertTrue(matches(mapped, "/api/mobile/assistant/summaries"));
        assertTrue(matches(mapped, "/api/mobile/calendar/snapshots"));
    }

    private boolean matches(MappedInterceptor interceptor, String path) {
        var request = new MockHttpServletRequest("GET", path);
        ServletRequestPathUtils.parseAndCache(request);
        return interceptor.matches(request);
    }
}
