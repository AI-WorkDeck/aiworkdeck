// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandConfig;
import com.checkba.brand.BrandTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The account address of a computer is set to a server the brand does not know (a test or private one). The other services
 * then have no address of their own: what is not set is off, and never falls back to the official servers.
 */
@ExtendWith(OutputCaptureExtension.class)
class UnknownAccountServerTest {

    private static final String SERVER = "http://127.0.0.1:18080";
    private static final List<String> SERVICES = List.of("relay", "case library", "feedback", "statistics", "plugins", "skills", "revoked", "packs");

    @TempDir
    Path home;

    @Test
    void whatIsNotSetIsOff() throws Exception {
        for (String site : new String[]{"", "cn", "intl"}) {
            Map<String, String> found = SiteProbe.start(home, "desktop", site, Map.of("AI_ACCOUNT_BASE_URL", SERVER)).addresses();
            assertEquals(SERVER, found.get("account"));
            assertOff(found, SERVICES);
        }
    }

    @Test
    void aServerSetInTheSiteTableIsTheSame() throws Exception {
        Map<String, String> found = SiteProbe.start(home, "desktop", "cn", Map.of("AI_ACCOUNT_SITES_CN_BASE_URL", SERVER)).addresses();
        assertEquals(SERVER, found.get("account"));
        assertEquals(SERVER + "/api/registry/plugins", found.get("plugins"), "the marketplace of the user's own server");
        assertEquals(SERVER + "/api/registry/skills", found.get("skills"));
        assertEquals(SERVER + "/api/registry/packs/revoked", found.get("revoked"));
        assertOff(found, List.of("relay", "case library", "feedback", "statistics", "packs"));
    }

    @Test
    void anAddressThatIsSetIsUsed() throws Exception {
        String own = "https://own.test/x", official = BrandConfig.get().host("intl", "telemetry");
        Map<String[], Map<String, String>> cases = new LinkedHashMap<>();
        cases.put(new String[]{"MOBILE_RELAY_BASE_URL", own}, Map.of("relay", own));
        cases.put(new String[]{"CLOUD_COLLAB_BASE_URL", own}, Map.of("case library", own));
        cases.put(new String[]{"TELEMETRY_INGEST_URL", own}, Map.of("statistics", own));
        cases.put(new String[]{"TELEMETRY_INGEST_URL", official}, Map.of("statistics", official));
        cases.put(new String[]{"AI_PLUGINS_REGISTRYURL", own}, Map.of("plugins", own));
        cases.put(new String[]{"AI_SKILLS_REGISTRYURL", own}, Map.of("skills", own));
        cases.put(new String[]{"AI_PACKS_REVOKED_URL", own}, Map.of("revoked", own));
        cases.put(new String[]{"AI_PACKS_BASE_URLS", own}, Map.of("packs", "[" + own + "]"));
        cases.put(new String[]{"AI_PACKS_BASE_URLS_0", own}, Map.of("packs", "[" + own + "]"));
        cases.put(new String[]{"AI_ACCOUNT_SITES_CN_PACKS_BASE_URL", own}, Map.of("packs", "[" + own + "]"));
        cases.put(new String[]{"AI_ACCOUNT_SITES_CN_TELEMETRY_INGEST_URL", own}, Map.of("statistics", own));
        cases.put(new String[]{"AI_ACCOUNT_SITES_CN_FEEDBACK_INGEST_URL", own}, Map.of("feedback", own));
        cases.put(new String[]{"AI_ACCOUNT_SITES_CN_REGISTRY_BASE_URL", own},
                Map.of("plugins", own + "/plugins", "skills", own + "/skills", "revoked", own + "/packs/revoked"));
        for (Map.Entry<String[], Map<String, String>> one : cases.entrySet()) {
            String[] setting = one.getKey();
            Map<String, String> found = SiteProbe.start(home, "desktop", "cn", Map.of("AI_ACCOUNT_BASE_URL", SERVER, setting[0], setting[1])).addresses();
            one.getValue().forEach((service, address) -> assertEquals(address, found.get(service), setting[0]));
            assertOff(found, SERVICES.stream().filter(service -> !one.getValue().containsKey(service)).toList());
        }
    }

    @Test
    void everyServiceThatIsOffHasOneLineInTheLog(CapturedOutput output) throws Exception {
        SiteProbe.start(home, "desktop", "cn", Map.of()).sites.logServicesThatAreOff();
        assertFalse(output.getAll().contains("没有设置，已关闭"), output.getAll());
        SiteProbe.start(home, "desktop", "cn", Map.of("AI_ACCOUNT_BASE_URL", SERVER, "AI_SKILLS_REGISTRYURL", "https://own.test/x")).sites.logServicesThatAreOff();
        for (String name : List.of("手机同步", "案件库", "反馈上传", "使用统计", "插件目录", "安装包目录", "安装包撤销名单")) {
            assertEquals(2, output.getAll().split(name + "：没有设置，已关闭", -1).length, name);
        }
        assertFalse(output.getAll().contains("技能目录：没有设置"), output.getAll());
    }

    /** A site can have further domains (aiworkdeck.us); an account there uses the same services as one on the main domain. */
    @Test
    void anExtraDomainOfASiteIsOfficial() throws Exception {
        Map<String, String> main = SiteProbe.start(home, "desktop", "intl", Map.of("AI_ACCOUNT_BASE_URL", "https://workdeck.ai")).addresses();
        for (String extra : new String[]{"https://www.aiworkdeck.us", "https://aiworkdeck.us", "https://AIWorkDeck.us:443/"}) {
            Map<String, String> found = SiteProbe.start(home, "desktop", "intl", Map.of("AI_ACCOUNT_BASE_URL", extra)).addresses();
            found.put("account", main.get("account"));
            assertEquals(main, found, extra);
            assertEquals("intl", BrandConfig.get().siteOf(extra));
        }
        assertEquals(null, BrandConfig.get().declaredSiteOf("https://aiworkdeck.us.example.test"));
    }

    /** An installed app with its own settings, also of another brand: everything comes from the brand as before. */
    @Test
    void theOfficialSitesAreUntouched() throws Exception {
        assertDeclared();
        BrandTestSupport.with("acme", this::assertDeclared);
    }

    private void assertDeclared() throws Exception {
        BrandConfig brand = BrandConfig.get();
        for (String site : new String[]{"cn", "intl"}) {
            Map<String, String> expected = new TreeMap<>();
            expected.put("site", site);
            expected.put("account", brand.host(site, "account"));
            expected.put("plugins", brand.host(site, "account") + "/api/registry/plugins");
            expected.put("skills", brand.host(site, "account") + "/api/registry/skills");
            expected.put("revoked", brand.host(site, "account") + "/api/registry/packs/revoked");
            expected.put("packs", brand.packs(site).toString());
            expected.put("statistics", brand.host(site, "telemetry"));
            expected.put("feedback", brand.host(site, "feedbackIngest"));
            expected.put("case library", String.valueOf(brand.isCaseLibraryOpen(site) ? brand.host(site, "caseLibrary") : null));
            expected.put("relay", brand.host(site, "cloudBackend"));
            SiteProbe app = SiteProbe.start(home, "desktop", site, Map.of());
            assertEquals(expected, app.addresses());
            assertTrue(app.sites.siteChosen());
        }
    }

    private static void assertOff(Map<String, String> found, List<String> services) {
        for (String service : services) {
            assertTrue(List.of("", "[]", "null").contains(found.get(service)), service + " goes to " + found.get(service));
        }
    }
}
