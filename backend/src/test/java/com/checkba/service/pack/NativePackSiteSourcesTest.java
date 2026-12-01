// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.pack;

import com.checkba.service.site.SiteProfile;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * D37: a fresh install starts with no site, so ai.packs.base-urls and ai.packs.revoked-url are resolved
 * at startup with the cn values. After the user picks International in the sign-in sheet, the running
 * backend must use the international pack host first, not keep reading from the mainland host until a restart.
 */
class NativePackSiteSourcesTest {

    private static final SiteProfile CN = new SiteProfile("cn", "AI WorkDeck", "https://www.aiworkdeck.com",
            "https://www.aiworkdeck.com/api/registry", "https://www.aiworkdeck.com/api/telemetry", "https://www.aiworkdeck.com/zh/account", "");
    private static final SiteProfile INTL = new SiteProfile("intl", "AI WorkDeck", "https://www.workdeck.ai",
            "https://www.workdeck.ai/api/registry", "https://www.workdeck.ai/api/telemetry", "https://www.workdeck.ai/account", "");

    /** What a fresh install resolves at startup (site.json missing → cn). */
    private static NativePackService serviceResolvedAtStartupAsCn(SiteProfile current) {
        PackProperties props = new PackProperties();
        props.setBaseUrls(new ArrayList<>(List.of("https://www.aiworkdeck.com/plugin-packs", "https://workdeck.ai/plugin-packs")));
        props.setRevokedUrl("https://www.aiworkdeck.com/api/registry/packs/revoked");
        NativePackService svc = new NativePackService(props, "", "0.92.0");
        SiteProfileService sites = mock(SiteProfileService.class);
        when(sites.baseUrl()).thenReturn(current.baseUrl());
        when(sites.profile()).thenReturn(current);
        when(sites.availableSites()).thenReturn(List.of(CN, INTL));
        ReflectionTestUtils.setField(svc, "siteProfileService", sites);
        return svc;
    }

    @Test
    void afterSwitchingToInternationalThePackHostOfThatSiteComesFirst() {
        NativePackService svc = serviceResolvedAtStartupAsCn(INTL);
        assertEquals(List.of("https://workdeck.ai/plugin-packs", "https://www.aiworkdeck.com/plugin-packs"), svc.packBaseUrls());
        assertEquals("https://www.workdeck.ai/api/registry/packs/revoked", svc.packsRevokedUrl());
    }

    @Test
    void onTheMainlandSiteTheOrderAndRevocationListStayAsConfigured() {
        NativePackService svc = serviceResolvedAtStartupAsCn(CN);
        assertEquals(List.of("https://www.aiworkdeck.com/plugin-packs", "https://workdeck.ai/plugin-packs"), svc.packBaseUrls());
        assertEquals("https://www.aiworkdeck.com/api/registry/packs/revoked", svc.packsRevokedUrl());
    }

    @Test
    void aCustomMirrorOrRevocationListIsLeftAlone() {
        PackProperties props = new PackProperties();
        props.setBaseUrls(new ArrayList<>(List.of("https://mirror.example.test/packs")));
        props.setRevokedUrl("https://mirror.example.test/revoked");
        NativePackService svc = new NativePackService(props, "", "0.92.0");
        SiteProfileService sites = mock(SiteProfileService.class);
        when(sites.baseUrl()).thenReturn(INTL.baseUrl());
        when(sites.profile()).thenReturn(INTL);
        when(sites.availableSites()).thenReturn(List.of(CN, INTL));
        ReflectionTestUtils.setField(svc, "siteProfileService", sites);
        assertEquals(List.of("https://mirror.example.test/packs"), svc.packBaseUrls());
        assertEquals("https://mirror.example.test/revoked", svc.packsRevokedUrl());
    }

    @Test
    void withoutASiteServiceTheConfiguredValuesAreUsed() {
        PackProperties props = new PackProperties();
        props.setBaseUrls(new ArrayList<>(List.of("https://www.aiworkdeck.com/plugin-packs", "https://workdeck.ai/plugin-packs")));
        NativePackService svc = new NativePackService(props, "", "0.92.0");
        assertEquals(props.getBaseUrls(), svc.packBaseUrls());
        assertEquals(props.getRevokedUrl(), svc.packsRevokedUrl());
    }
}
