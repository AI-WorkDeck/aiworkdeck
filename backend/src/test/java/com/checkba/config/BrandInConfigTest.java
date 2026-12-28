// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.brand.BrandTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** What the web layer really answers with, for the default brand and for another one. */
class BrandInConfigTest {

    @Test
    void theDefaultBrandIsUnchanged() {
        assertEquals(Set.of("https://addin.aiworkdeck.com", "https://addin.workdeck.ai"), CorsConfig.localAddinOrigins());
        assertEquals("https://github.com/AI-WorkDeck/aiworkdeck", sourceHeader());
        assertEquals("hi@aiworkdeck.com", PhoneLoginGuard.supportEmail());
    }

    @Test
    void anotherBrandAnswersWithItsOwnValues() throws Exception {
        BrandTestSupport.with("acme", () -> {
            assertEquals(Set.of("https://api.acmedesk.example", "https://api.acmedesk.test"), CorsConfig.localAddinOrigins());
            assertNull(sourceHeader(), "no source address, no header");
            assertEquals("help@acmedesk.example", PhoneLoginGuard.supportEmail());
        });
    }

    private static String sourceHeader() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        SourceCodeNoticeFilter.addTo(response);
        return response.getHeader("X-Source-Code");
    }
}
