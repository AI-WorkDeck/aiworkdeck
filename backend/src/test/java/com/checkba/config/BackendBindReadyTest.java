// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BackendBindReadyTest {
    private static final String GENERATION = "744d3b87-deb9-428e-b7fb-f87b4bc89b18";

    @Test void reportsOnlyTheSelectedActualConnectorWithoutCredentials() {
        assertEquals("AWD_BACKEND_BOUND " + GENERATION + " 123 5269",
                BackendBindReady.message(5269, "5269", GENERATION, 123));
        assertNull(BackendBindReady.message(5270, "5269", GENERATION, 123));
        assertNull(BackendBindReady.message(0, "0", GENERATION, 123));
        assertNull(BackendBindReady.message(65536, "65536", GENERATION, 123));
        assertNull(BackendBindReady.message(5269, "5269", GENERATION, 0));
    }

    @Test void ordinaryServerLaunchAndMalformedNotificationConfigurationStaySilent() {
        assertNull(BackendBindReady.message(5269, null, null, 123));
        assertNull(BackendBindReady.message(5269, "5269", null, 123));
        assertNull(BackendBindReady.message(5269, "5269", "malformed", 123));
        assertNull(BackendBindReady.message(5269, "05269", GENERATION, 123));
        assertNull(BackendBindReady.message(5269, "5269", GENERATION + "\n", 123));
    }
}
