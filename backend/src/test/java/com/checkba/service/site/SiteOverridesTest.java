// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An override that is set on a computer or a server today gives the same addresses as in 0.97.2. The expected file was
 * recorded with the code of the tag v0.97.2, by the same calls ({@link SiteProbe}); this test cannot write it.
 */
class SiteOverridesTest {

    @TempDir
    Path home;

    @Test
    void everyOverrideGivesTheAddressesOf0972() throws Exception {
        Map<String, Map<String, String>> expected = new ObjectMapper().readValue(
                Path.of("src/test/resources/brand/site-overrides.json").toFile(), new com.fasterxml.jackson.core.type.TypeReference<>() { });
        Map<String, Map<String, String>> now = current();
        assertEquals(expected.keySet(), now.keySet());
        // One deliberate difference: 0.97.2 sent the statistics of one site to the official address of the other when an
        // override was empty, only the site was fixed, or a server had only an international account address. They go to
        // the address of their own site now (dev-board#2645): the chosen one on a computer, the one of the account on a server.
        Map<String, String> official = Map.of("cn", "https://www.aiworkdeck.com/api/telemetry", "intl", "https://www.workdeck.ai/api/telemetry");
        int corrected = 0;
        for (Map.Entry<String, Map<String, String>> entry : expected.entrySet()) {
            Map<String, String> addresses = entry.getValue();
            String own = official.get(entry.getKey().startsWith("desktop") ? addresses.get("site") : addresses.get("account").endsWith("workdeck.ai") ? "intl" : "cn");
            if (official.containsValue(addresses.get("statistics")) && !own.equals(addresses.put("statistics", own))) corrected++;
        }
        assertEquals(10, corrected);
        // A second one: with the account on a server the brand does not know, a computer used the official addresses for
        // everything else. What has no address of its own is off now; the catalogues of a site follow the account
        // address in its entry of the site table, as its own server has them.
        int off = 0;
        for (Map.Entry<String, Map<String, String>> entry : expected.entrySet()) {
            Map<String, String> addresses = entry.getValue();
            String account = addresses.get("account");
            if (!entry.getKey().startsWith("desktop") || account.contains("workdeck")) continue;
            off++;
            for (String service : new String[]{"relay", "feedback", "statistics"}) addresses.put(service, "");
            addresses.put("case library", "null"); // not there at all
            addresses.put("packs", "[]");
            String catalogues = account.startsWith("https://only-") ? account + "/api/registry/" : "";
            addresses.put("plugins", catalogues.isEmpty() ? "" : catalogues + "plugins");
            addresses.put("skills", catalogues.isEmpty() ? "" : catalogues + "skills");
            addresses.put("revoked", catalogues.isEmpty() ? "" : catalogues + "packs/revoked");
        }
        assertEquals(9, off);
        List<String> different = new ArrayList<>();
        expected.forEach((when, addresses) -> addresses.forEach((service, address) -> {
            String found = now.get(when).get(service);
            if (!address.equals(found)) different.add(when + ": " + service + " was " + address + ", is " + found);
        }));
        assertEquals("", String.join("\n", different));
    }

    private Map<String, Map<String, String>> current() throws Exception {
        Map<String, Map<String, String>> out = new TreeMap<>();
        for (Map<String, String> override : overrides()) {
            for (String site : new String[]{"", "cn", "intl"}) {
                out.put("desktop, site " + (site.isEmpty() ? "not chosen" : site) + ", " + override, SiteProbe.start(home, "desktop", site, override).addresses());
            }
            for (String profile : new String[]{"cloud", "case"}) {
                out.put(profile + ", " + override, SiteProbe.start(home, profile, "", override).addresses());
            }
        }
        return out;
    }

    static List<Map<String, String>> overrides() {
        String cn = "https://www.aiworkdeck.com", intl = "https://www.workdeck.ai", cnPacks = cn + "/plugin-packs", intlPacks = "https://workdeck.ai/plugin-packs";
        List<Map<String, String>> out = new ArrayList<>();
        out.add(Map.of());
        for (String key : new String[]{"PACKS_BASE_URL", "REGISTRY_BASE_URL", "TELEMETRY_INGEST_URL", "BASE_URL"}) {
            for (String value : new String[]{"https://only-%s.test/x/", ""}) {
                String a = "AI_ACCOUNT_SITES_CN_" + key, b = "AI_ACCOUNT_SITES_INTL_" + key;
                out.add(Map.of(a, value.formatted("cn")));
                out.add(Map.of(b, value.formatted("intl")));
                out.add(two(a, value.formatted("cn"), b, value.formatted("intl")));
            }
        }
        out.add(two("AI_ACCOUNT_SITES_CN_PACKS_BASE_URL", intlPacks, "AI_ACCOUNT_SITES_INTL_PACKS_BASE_URL", cnPacks));
        for (String value : new String[]{"https://m1.test,https://m2.test", cnPacks + "," + intlPacks, intlPacks + "," + cnPacks, cnPacks, ""}) out.add(Map.of("AI_PACKS_BASE_URLS", value));
        out.add(two("AI_PACKS_BASE_URLS_0", "https://m1.test", "AI_PACKS_BASE_URLS_1", intlPacks));
        for (String value : new String[]{"https://m1.test/revoked", cn + "/api/registry/packs/revoked", intl + "/api/registry/packs/revoked", ""}) out.add(Map.of("AI_PACKS_REVOKED_URL", value));
        for (String value : new String[]{"https://m1.test/plugins", cn + "/api/registry/plugins", intl + "/api/registry/plugins", "https://workdeck.ai/api/registry/plugins"}) out.add(Map.of("AI_PLUGINS_REGISTRYURL", value));
        for (String value : new String[]{"https://m1.test/skills", cn + "/api/registry/skills", intl + "/api/registry/skills"}) out.add(Map.of("AI_SKILLS_REGISTRYURL", value));
        for (String value : new String[]{"https://m1.test/t", ""}) out.add(Map.of("TELEMETRY_INGEST_URL", value));
        for (String value : new String[]{cn, "https://aiworkdeck.com", intl, "https://workdeck.ai", "http://localhost:3000"}) out.add(Map.of("AI_ACCOUNT_BASE_URL", value));
        out.add(two("AI_ACCOUNT_BASE_URL", intl, "AI_ACCOUNT_RESOLVED_SITE", "intl"));
        out.add(Map.of("AI_ACCOUNT_DEFAULT_SITE", "intl"));
        out.add(Map.of("AI_ACCOUNT_SITES_INTL_ENABLED", "false"));
        out.add(Map.of("MOBILE_RELAY_BASE_URL", "https://relay.test"));
        out.add(Map.of("CLOUD_COLLAB_BASE_URL", "https://case.test"));
        return out;
    }

    private static Map<String, String> two(String a, String x, String b, String y) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put(a, x);
        out.put(b, y);
        return out;
    }
}
