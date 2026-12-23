// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandTestSupport;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** After a site switch every service uses the addresses it would have after a fresh start on that site. */
class SiteSwitchAddressesTest {

    @TempDir
    Path home;

    @Test
    void theDefaultBrandWithEveryOverride() throws Exception {
        sameAsAFreshStart(SiteOverridesTest.overrides());
    }

    @Test
    void aBrandWithDifferentServicesPerSite() throws Exception {
        for (String left : new String[]{"cn", "intl"}) {
            BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/" + left + "/hosts"))
                    .remove(List.of("registry", "packs", "telemetry", "feedbackIngest")), () -> sameAsAFreshStart(List.of(Map.of())));
        }
    }

    /** The case of the review: the first site has no marketplace and no packs. */
    @Test
    void theMarketplaceAppearsWithTheSwitch() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/cn/hosts")).remove(List.of("registry", "packs")), () -> {
            SiteProbe app = SiteProbe.start(home, "desktop", "cn", Map.of());
            assertEquals("", app.addresses().get("plugins"));
            assertEquals("[]", app.addresses().get("packs"));
            Map<String, String> after = app.switchTo("intl").addresses();
            assertEquals("https://www.acmedesk.test/api/registry/plugins", after.get("plugins"));
            assertEquals("https://www.acmedesk.test/api/registry/skills", after.get("skills"));
            assertEquals("https://www.acmedesk.test/api/registry/packs/revoked", after.get("revoked"));
            assertEquals("[https://www.acmedesk.test/plugin-packs]", after.get("packs"));
            assertEquals("", app.switchTo("cn").addresses().get("plugins"), "and it is gone again on the way back");
        });
    }

    private void sameAsAFreshStart(List<Map<String, String>> overrides) throws Exception {
        List<String> different = new ArrayList<>();
        int switched = 0;
        for (Map<String, String> override : overrides) {
            for (String[] way : new String[][]{{"cn", "intl"}, {"intl", "cn"}, {"", "intl"}}) {
                SiteProbe app = SiteProbe.start(home, "desktop", way[0], override);
                Map<String, String> after;
                try {
                    after = app.switchTo(way[1]).addresses();
                } catch (IllegalArgumentException refused) {
                    continue; // a pinned address, or a site that is switched off or without an address
                }
                switched++;
                Map<String, String> fresh = SiteProbe.start(home, "desktop", way[1], override).addresses();
                if (!fresh.equals(after)) different.add(override + " " + way[0] + " to " + way[1] + "\n  after the switch " + after + "\n  fresh start      " + fresh);
            }
        }
        assertTrue(switched >= 2 * overrides.size(), "only " + switched + " switches were possible");
        assertEquals("", String.join("\n", different));
    }
}
