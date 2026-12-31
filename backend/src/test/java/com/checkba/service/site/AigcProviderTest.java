// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.site;

import com.checkba.brand.BrandTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class AigcProviderTest {
    @TempDir Path state;

    private String server(String stated, String address) {
        return AigcProvider.nameFor(new SiteProfileService(false, address, stated, state.toString(), new SiteProperties()));
    }

    @Test void onlyTheMainlandSiteWithAnAddressOfTheBrand() {
        for (String stated : new String[]{"", "cn"}) assertEquals("北京京微资易科技有限公司", server(stated, "https://www.aiworkdeck.com"));
        for (String address : new String[]{"https://ai.lawfirm.example", "https://stg.aiworkdeck.com", "http://127.0.0.1:3000", "http://localhost:3000", "https://www.workdeck.ai"})
            for (String stated : new String[]{"", "cn", "intl"}) assertNull(server(stated, address), stated + " " + address);
        assertNull(server("intl", "https://www.aiworkdeck.com"));
        assertNull(AigcProvider.nameFor(null));
    }

    @Test void aDesktopThatHasNotChosenASiteNamesNobody() {
        assertNull(AigcProvider.nameFor(new SiteProfileService(true, "https://www.aiworkdeck.com", "", state.toString(), new SiteProperties())));
    }

    @Test void aBrandWithoutTheNameNamesNobody() throws Exception {
        BrandTestSupport.with("acme", () -> assertNull(server("cn", "https://www.aiworkdeck.com")));
    }
}
