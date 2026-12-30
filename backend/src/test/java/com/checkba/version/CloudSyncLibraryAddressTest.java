// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Which case library a case is in, kept on this computer without any account or key. */
class CloudSyncLibraryAddressTest {
    @Test
    void oneCaseLibraryHasOneAddressAndNoAccountOrKeyInIt() {
        for (String url : new String[] {"https://case.example", "https://case.example/", "HTTPS://Case.Example:443//", " https://case.example ",
                "https://synthetic-user:synthetic-key@case.example/", "https://case.example/?token=synthetic#part"})
            assertEquals("https://case.example", CloudSyncService.plainAddress(url), url);
        assertEquals("http://case_server:9797/firm/A", CloudSyncService.plainAddress("http://case_server:9797/firm/A/"));
        assertEquals("http://[::1]:9797", CloudSyncService.plainAddress("http://[::1]:9797"));
    }

    @Test
    void differentCaseLibrariesStayDifferent() {
        assertNotEquals(CloudSyncService.plainAddress("http://10.0.0.5:9797"), CloudSyncService.plainAddress("http://10.0.0.5:9798"));
        assertNotEquals(CloudSyncService.plainAddress("http://case.example"), CloudSyncService.plainAddress("https://case.example"));
        assertNotEquals(CloudSyncService.plainAddress("https://case.example/a"), CloudSyncService.plainAddress("https://case.example/b"));
    }

    @Test
    void anAddressThatIsNoneIsUnknown() {
        for (String url : new String[] {null, "", "case.example", "https://", "not an address", "zzz://case.example"})
            assertNull(CloudSyncService.plainAddress(url), String.valueOf(url));
    }
}
