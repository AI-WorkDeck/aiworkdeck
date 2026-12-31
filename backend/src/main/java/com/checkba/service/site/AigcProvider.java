// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.site;

import com.checkba.brand.BrandConfig;

/** Whose name goes into the label of AI-generated content (GB 45438-2025, Appendix E). */
public final class AigcProvider {
    private static final String MAINLAND = "cn";

    private AigcProvider() {}

    /**
     * The company the brand names for its mainland site (sites.cn.legal.aigcProducer); null anywhere else. Both must say
     * mainland: the site of this installation, and its account address, which has to be one the brand declares. So a
     * self-hosted, staging or local address, the international site and a desktop that has not chosen a site name nobody.
     *
     * <p>A server installed with our brand that still has our account address cannot be told apart here. Code that runs
     * on servers needs its own switch as well, off by default (mobile.assistant.aigc-label-enabled).
     */
    public static String nameFor(SiteProfileService sites) {
        if (sites == null || !sites.siteChosen() || !MAINLAND.equals(sites.statisticsSite())
                || !MAINLAND.equals(BrandConfig.get().declaredSiteOf(sites.baseUrl()))) return null;
        String name = BrandConfig.get().text("sites." + MAINLAND + ".legal.aigcProducer");
        return name == null || name.isBlank() ? null : name;
    }
}
