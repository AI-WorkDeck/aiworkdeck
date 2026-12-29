// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.service.site.SiteProfileService;
import com.checkba.service.site.SiteProperties;
import com.checkba.version.OfficialCloudEndpoint;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Which site an account belongs to, and what a site offers: exactly what the brand says, nothing derived. */
class BrandSitesTest {

    @TempDir
    Path dir;

    @Test
    void theSiteOfAnAccountIsFoundByItsConfiguredAddress() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/intl/hosts")).put("account", "https://login.example.org"), () -> {
            assertEquals("intl", OfficialCloudEndpoint.siteOf("https://login.example.org"));
            assertEquals("intl", OfficialCloudEndpoint.siteOf("https://www.acmedesk.test"));
            assertEquals("cn", OfficialCloudEndpoint.siteOf("https://www.acmedesk.example"));
            assertEquals("https://library.acmedesk.test", OfficialCloudEndpoint.resolve("", "https://login.example.org"),
                    "acme declares an international case library");
        });
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites")).put("default", "intl"), () ->
            assertEquals("intl", OfficialCloudEndpoint.siteOf("https://staging.example.net"), "unknown: the default site"));
    }

    /** The cases of the review: two sign-in servers that differ in the port, and a website below the domain of the other site. */
    @Test
    void theWholeOriginCountsAndNoPartOfADomain() throws Exception {
        BrandTestSupport.withChange("acme", brand -> {
            ((ObjectNode) brand.at("/sites/cn/hosts")).put("account", "https://accounts.example.org:8443");
            ((ObjectNode) brand.at("/sites/intl/hosts")).put("account", "https://accounts.example.org:9443");
            ((ObjectNode) brand.at("/sites/intl/web")).put("origin", "https://us.acmedesk.example");
        }, () -> {
            for (String[] expected : new String[][]{
                    {"https://accounts.example.org:8443", "cn"}, {"https://accounts.example.org:9443", "intl"},
                    {"HTTPS://Accounts.Example.org:9443/", "intl"}, {"https://accounts.example.org", "cn"},
                    {"https://us.acmedesk.example", "intl"}, {"https://us.acmedesk.example:443/account", "intl"}, {"https://US.acmedesk.example./", "intl"},
                    {"https://www.acmedesk.example", "cn"}, {"https://other.us.acmedesk.example", "cn"},
                    {"https://us.acmedesk.example.evil.test", "cn"}, {"not an address", "cn"}, {null, "cn"}}) {
                assertEquals(expected[1], OfficialCloudEndpoint.siteOf(expected[0]), expected[0]);
            }
            assertEquals("https://library.acmedesk.test", OfficialCloudEndpoint.resolve("", "https://accounts.example.org:9443"));
            assertEquals("https://api.acmedesk.test", BrandConfig.get().host(OfficialCloudEndpoint.siteOf("https://accounts.example.org:9443"), "cloudBackend"));
        });
    }

    /** brand_zip.py packs the first of these hosts; brand-zip.test.mjs has the same cases. */
    @Test
    void firmPortalsOfEverySiteThatIsOnCount() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/intl/hosts")).putArray("firmPortals").add("portal.acmedesk.test/all"),
            () -> assertEquals(List.of("portal.acmedesk.test"), BrandConfig.get().firmPortalHosts()));
        BrandTestSupport.withChange("acme", brand -> {
            ((ObjectNode) brand.at("/sites")).put("default", "intl");
            ((ObjectNode) brand.at("/sites/cn/hosts")).putArray("firmPortals").add("portal.acmedesk.example/all");
            ((ObjectNode) brand.at("/sites/intl/hosts")).putArray("firmPortals").add("portal.acmedesk.test/all");
        }, () -> assertEquals(List.of("portal.acmedesk.test", "portal.acmedesk.example"), BrandConfig.get().firmPortalHosts()));
        BrandTestSupport.withChange("acme", brand -> {
            ((ObjectNode) brand.at("/sites")).put("default", "intl");
            ((ObjectNode) brand.at("/sites/cn")).put("enabled", false);
            ((ObjectNode) brand.at("/sites/cn/hosts")).putArray("firmPortals").add("portal.acmedesk.example/all");
        }, () -> assertEquals(List.of(), BrandConfig.get().firmPortalHosts(), "a site that is off"));
        assertEquals(java.util.Set.of("aifirm.aiworkdeck.com", "ai-firm.aiworkdeck.com"), java.util.Set.copyOf(BrandConfig.get().firmPortalHosts()));
    }

    /** dev-board#2939 */
    @Test
    void fileDownloadHostsAreAskedPerSiteAndTheDefaultBrandHasNone() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/cn/hosts")).putArray("fileDownloads").add("files-dl.acmedesk.example"), () -> {
            assertEquals(List.of("files-dl.acmedesk.example"), BrandConfig.get().fileDownloadHosts("cn"));
            assertEquals(List.of(), BrandConfig.get().fileDownloadHosts("intl"));
            assertEquals(List.of("files-dl.acmedesk.example"), BrandConfig.get().allFileDownloadHosts());
        });
        assertEquals(List.of(), BrandConfig.get().allFileDownloadHosts());
    }

    @Test
    void noRegistryMeansNoMarketplace() throws Exception {
        BrandTestSupport.withChange("acme", brand -> {
            ((ObjectNode) brand.at("/sites/cn/hosts")).remove(List.of("registry", "telemetry"));
            ((ObjectNode) brand.at("/sites/intl/hosts")).remove(List.of("registry", "telemetry"));
        }, () -> {
            for (String profile : new String[]{"desktop", "cloud"}) {
                Map<String, String> all = ResolvedProperties.of(profile);
                for (String key : new String[]{"ai.plugins.registry-url", "ai.skills.registry-url", "ai.packs.revoked-url"}) {
                    assertEquals("", all.get(key), profile + " " + key);
                }
            }
            SiteProperties.Site cn = new SiteProperties.Site();
            cn.setBaseUrl("https://www.acmedesk.example");
            SiteProperties properties = new SiteProperties();
            properties.getSites().put("cn", cn);
            SiteProfileService sites = new SiteProfileService(true, "https://www.acmedesk.example", "cn", dir.toString(), properties);
            assertEquals("", sites.profile().registryBaseUrl());
            assertEquals("", sites.profile().telemetryIngestUrl());
            assertFalse(sites.mayContact(""), "no address, no request");
        });
    }

    @Test
    void theDesktopUsesThePackMirrorsOfItsSiteInOrder() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((ArrayNode) brand.at("/sites/cn/hosts/packs")).add("https://mirror.acmedesk.example/packs"), () -> {
            String expected = "https://www.acmedesk.example/plugin-packs,https://mirror.acmedesk.example/packs";
            assertEquals(expected, ResolvedProperties.of("desktop").get("ai.packs.base-urls"));
            assertEquals(expected, ResolvedProperties.of("cloud").get("ai.packs.base-urls"));
        });
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/cn/hosts")).remove("packs"), () ->
            assertEquals("", ResolvedProperties.of("desktop").getOrDefault("ai.packs.base-urls", "")));
    }

    /** Our own users keep both mirrors, the one of their site first; the international order is what the code added before. */
    @Test
    void thePackMirrorsOfTheDefaultBrandAreUnchanged() throws Exception {
        String cn = "https://www.aiworkdeck.com/plugin-packs", intl = "https://workdeck.ai/plugin-packs";
        for (String profile : new String[]{"desktop", "cloud"}) {
            assertEquals(cn + "," + intl, ResolvedProperties.of(profile).get("ai.packs.base-urls"), profile);
        }
        Files.writeString(dir.resolve("site.json"), "{\"site\":\"intl\"}");
        String before = System.getProperty("security.license.dir");
        System.setProperty("security.license.dir", dir.toString());
        try {
            assertEquals(intl + "," + cn, ResolvedProperties.of("desktop").get("ai.packs.base-urls"));
            assertEquals(cn + "," + intl, ResolvedProperties.of("cloud").get("ai.packs.base-urls"), "a server does not read site.json");
        } finally {
            if (before == null) System.clearProperty("security.license.dir");
            else System.setProperty("security.license.dir", before);
        }
    }

    @Test
    void packsAreCheckedWithTheKeysOfPluginsUnlessTheBrandSeparatesThem() throws Exception {
        Map<String, String> all = ResolvedProperties.of("desktop");
        assertEquals(all.get("ai.plugins.registry-public-key"), all.get("ai.packs.registry-public-key"));

        String plugins = pem("registry"), packs = pem("update");
        assertNotEquals(plugins, packs, "the sample needs two different keys");
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/trust")).putArray("packKeys").add("keys/update.pub.pem"), () -> {
            for (String profile : new String[]{"desktop", "cloud"}) {
                Map<String, String> own = ResolvedProperties.of(profile);
                assertEquals(plugins, own.get("ai.plugins.registry-public-key"), profile);
                assertEquals(packs, own.get("ai.packs.registry-public-key"), profile);
            }
        });
    }

    private static String pem(String key) throws Exception {
        return Files.readString(Path.of("../brand/fixtures/acme/keys", key + ".pub.pem")).strip();
    }
}
