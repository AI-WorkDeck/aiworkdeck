// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandConfig;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The addresses that follow from a site: what the brand declares for it, with the overrides an operator set
 * ({@code ai.account.sites.<id>.*}, usually as environment variables). {@link SiteEnvironmentPostProcessor} puts them into
 * the configuration at the start and again when the user switches the site, so both give the same state.
 *
 * <p>Three cases for every address: the brand does not offer the service on this site, so it is empty; an operator set
 * it to something, so that is used; an operator set it to nothing, which keeps the meaning it always had (see below).
 * SiteOverridesTest compares all overrides with 0.97.2.
 */
final class SiteAddresses {

    private SiteAddresses() { }

    static Map<String, Object> of(Environment environment, String siteId) {
        BrandConfig brand = BrandConfig.get();
        String prefix = "ai.account.sites." + siteId + ".";
        Map<String, Object> out = new LinkedHashMap<>();

        String account = environment.getProperty(prefix + "base-url");
        if (account != null && !account.isBlank()) out.put("ai.account.base-url", account);

        // An override with nothing in it: the general setting stays, which is the one of the default site
        String statistics = environment.getProperty(prefix + "telemetry-ingest-url");
        if (statistics != null && !statistics.isBlank()) out.put("telemetry.ingest-url", statistics);
        else if (brand.host(siteId, "telemetry") == null) out.put("telemetry.ingest-url", "");

        String registry = registry(siteId, account, environment.getProperty(prefix + "registry-base-url"));
        out.put("ai.plugins.registry-url", below(registry, "/plugins"));
        out.put("ai.skills.registry-url", below(registry, "/skills"));
        out.put("ai.packs.revoked-url", below(registry, "/packs/revoked"));

        out.put("ai.packs.base-urls", String.join(",", packs(environment, siteId)));
        return out;
    }

    /** Empty when the brand has no marketplace on the site. An override with nothing in it means the usual address below the account server. */
    static String registry(String siteId, String account, String configured) {
        if (configured != null && !configured.isBlank()) return trimSlash(configured);
        return BrandConfig.get().host(siteId, "registry") == null || account == null || account.isBlank() ? "" : trimSlash(account) + "/api/registry";
    }

    /**
     * The pack mirrors of a site in the order of the brand. {@code packs-base-url} of a site replaces the first mirror of
     * that site, in the list of every site that names it; set to nothing, it removes it there. For the site itself nothing
     * means: the list of the default site.
     */
    static List<String> packs(Environment environment, String siteId) {
        BrandConfig brand = BrandConfig.get();
        String own = mirror(environment, siteId);
        if (own.isEmpty()) return brand.packs(siteId).isEmpty() ? List.of() : brand.packs(brand.text("sites.default"));
        if (brand.packs(siteId).isEmpty()) return List.of(own);
        List<String> out = new ArrayList<>();
        for (String declared : brand.packs(siteId)) {
            String used = declared;
            for (String site : List.of(siteId, siteId.equals("cn") ? "intl" : "cn")) {
                if (!brand.packs(site).isEmpty() && brand.packs(site).get(0).equals(declared)) {
                    used = mirror(environment, site);
                    break;
                }
            }
            if (!used.isEmpty()) out.add(trimSlash(used));
        }
        return out;
    }

    private static String mirror(Environment environment, String siteId) {
        String url = environment.getProperty("ai.account.sites." + siteId + ".packs-base-url");
        return url == null ? "" : trimSlash(url.trim());
    }

    private static String below(String registry, String path) {
        return registry.isEmpty() ? "" : registry + path;
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
