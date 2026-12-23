// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.service.pack.BuildProfile;
import com.checkba.util.ProductIdentity;
import com.checkba.version.OfficialCloudEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** With another brand nothing of the default brand is left, and an absent value does not fall back to ours. */
class OtherBrandTest {

    private static final Pattern DEFAULT_BRAND = Pattern.compile(
            "\\.aiworkdeck|aiworkdeck\\.|workdeck\\.ai|AI ?WorkDeck|公富|京微|SMS_483655011|MCowBQYDK2VwAyEA(jAbnyl44|60REQYKp)");

    @ParameterizedTest
    @ValueSource(strings = {"", "desktop", "cloud", "case"})
    void noPropertyHoldsAValueOfTheDefaultBrand(String profile) throws Exception {
        BrandTestSupport.with("acme", () -> {
            Map<String, String> all = profile.isEmpty() ? ResolvedProperties.of() : ResolvedProperties.of(profile);
            all.forEach((key, value) -> assertFalse(DEFAULT_BRAND.matcher(value).find(), key + " = " + value));
            assertEquals("https://www.acmedesk.example", all.get("ai.account.base-url"));
            assertEquals("https://www.acmedesk.test/api/registry", all.get("ai.account.sites.intl.registry-base-url"));
            if (profile.equals("desktop")) assertTrue(all.get("spring.datasource.url").startsWith("jdbc:h2:file:~/.acmedesk/local;"));
            assertEquals("Your Acme Desk code is {code}. It expires in 5 minutes.", all.get("sms.intl.template"));
        });
    }

    @Test
    void theCaseLibraryOfTheDefaultBrandIsNotOfficialForAnotherBrand() throws Exception {
        assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.aiworkdeck.com", ""));
        BrandTestSupport.with("acme", () -> {
            assertFalse(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.aiworkdeck.com", ""));
            assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://library.acmedesk.example", ""));
            assertEquals("https://library.acmedesk.example", OfficialCloudEndpoint.resolve("", "https://www.acmedesk.example"));
            assertTrue(OfficialCloudEndpoint.isInternationalSite("https://www.acmedesk.test"));
            assertFalse(OfficialCloudEndpoint.isInternationalSite("https://www.workdeck.ai"));
            assertTrue(ProductIdentity.userAgent("x").startsWith("AcmeDesk/"));
        });
    }

    @Test
    void theDataFolderIsNamedByTheBrand() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        assertEquals(home.resolve(".aiworkdeck"), BrandConfig.get().dataDir());
        BrandTestSupport.with("acme", () -> assertEquals(home.resolve(".acmedesk"), BrandConfig.get().dataDir()));
    }

    @Test
    void theBrandLeavesOutPluginsAndServices() throws Exception {
        assertFalse(BuildProfile.excludesPlugin("theme-anime-twilight"));
        BrandTestSupport.with("acme", () -> {
            assertTrue(BuildProfile.excludesPlugin("theme-anime-twilight"));
            assertTrue(BuildProfile.excludes("kokoro-service"));
            assertFalse(BuildProfile.excludesPlugin("calendar"));
            assertFalse(BuildProfile.isClean());
            Map<String, Object> shown = new java.util.HashMap<>();
            com.checkba.service.account.BqtBilling.copyBillingFields(Map.of("billingLine", "bqt", "bqtMember", Map.of("points", 1)), shown);
            assertEquals("standard", shown.get("billingLine"));
            assertNull(shown.get("bqtMember"));
        });
    }

    /** onesite has the mainland site only and none of the optional blocks. */
    @Test
    void absentValuesStayEmpty() throws Exception {
        BrandTestSupport.with("onesite", () -> {
            for (String profile : new String[]{"desktop", "cloud", "case"}) {
                Map<String, String> all = ResolvedProperties.of(profile);
                all.forEach((key, value) -> {
                    assertFalse(DEFAULT_BRAND.matcher(value).find(), key + " = " + value);
                    assertFalse(value.contains("${brand"), key + " = " + value);
                });
                for (String key : new String[]{"ai.packs.base-urls", "telemetry.ingest-url",
                        "ai.account.sites.cn.feedback-ingest-url"}) {
                    assertEquals("", all.get(key), key);
                }
                assertEquals("false", all.get("ai.account.sites.intl.enabled"));
            }
            BrandConfig brand = BrandConfig.get();
            assertNull(brand.sourceUrl());
            assertNull(OfficialCloudEndpoint.resolve("", brand.host("cn", "account")));
            assertEquals("", brand.resolve("[[web.intl]][[web.us]][[source.url]]", "en-US"));
        });
    }

    @Test
    void aSiteThatIsSwitchedOffIsAbsent(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        String json = Files.readString(Path.of("../brand/fixtures/acme/brand.json"));
        var brand = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        ((com.fasterxml.jackson.databind.node.ObjectNode) brand.at("/sites/intl")).put("enabled", false);
        Files.writeString(dir.resolve("brand.json"), brand.toString());
        BrandConfig one = BrandConfig.load(dir);
        assertNull(one.host("intl", "cloudBackend"));
        assertEquals(1, one.caseLibraryHosts().size());
        assertEquals(1, one.webDomains().size());
    }

    @Test
    void openItemsShowAsTodoAndReachNoServer(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("brand.json"), """
                {"contact":{"supportEmail":"TODO later"},"sites":{"cn":{"hosts":{"account":"TODO: address"}}}}""");
        BrandConfig draft = BrandConfig.load(dir);
        assertEquals("TODO", draft.supportEmail());
        assertEquals("https://todo.invalid", draft.host("cn", "account"));
    }
}
