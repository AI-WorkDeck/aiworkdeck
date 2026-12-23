// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.pack;

import org.junit.jupiter.api.Test;
import com.checkba.service.site.SiteProfileService;
import com.checkba.service.site.SiteProperties;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * D37: a fresh install starts with no site, so ai.packs.base-urls and ai.packs.revoked-url are resolved
 * at startup with the cn values. After the user picks International in the sign-in sheet, the running
 * backend must use the international pack host first, not keep reading from the mainland host until a restart.
 */
class NativePackSiteSourcesTest {

    private static final String CN = "https://www.aiworkdeck.com", INTL = "https://www.workdeck.ai";

    /** A desktop app whose account is on the given site; the lists are the ones it was started with. */
    private static NativePackService service(String account, String packs, String revoked) {
        MockEnvironment environment = new MockEnvironment().withProperty("security.local-mode", "true")
                .withProperty("ai.account.sites.cn.packs-base-url", CN + "/plugin-packs")
                .withProperty("ai.account.sites.intl.packs-base-url", "https://workdeck.ai/plugin-packs")
                .withProperty("ai.packs.base-urls", packs).withProperty("ai.packs.revoked-url", revoked);
        SiteProperties table = new SiteProperties();
        for (String[] site : new String[][]{{"cn", CN}, {"intl", INTL}}) {
            SiteProperties.Site row = new SiteProperties.Site();
            row.setBaseUrl(site[1]);
            table.getSites().put(site[0], row);
        }
        SiteProfileService sites = new SiteProfileService(true, account, account.equals(INTL) ? "intl" : "cn", System.getProperty("java.io.tmpdir"), table);
        ReflectionTestUtils.setField(sites, "environment", environment);
        PackProperties props = new PackProperties();
        NativePackService svc = new NativePackService(props, "", "0.92.0");
        ReflectionTestUtils.setField(svc, "siteProfileService", sites);
        return svc;
    }

    /** What a fresh install resolves at startup (site.json missing → cn). */
    private static NativePackService serviceResolvedAtStartupAsCn(String account) {
        return service(account, CN + "/plugin-packs,https://workdeck.ai/plugin-packs", CN + "/api/registry/packs/revoked");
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
        NativePackService svc = service(INTL, "https://mirror.example.test/packs", "https://mirror.example.test/revoked");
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
