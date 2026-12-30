// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class ClientAgentBuilderControllerLogTest {
    /** The message may repeat what the case library answered; the log keeps the type and the place only. */
    @Test
    void anUnreachableCaseLibraryIsLoggedWithoutItsWords() {
        ClientAgentBuilderController controller = mock(ClientAgentBuilderController.class, CALLS_REAL_METHODS);
        try (CapturedLogs logs = new CapturedLogs(ClientAgentBuilderController.class.getName())) {
            assertEquals(502, controller.onUnreachable(new IllegalStateException(CapturedLogs.MARK + " " + CapturedLogs.ENGLISH)).getStatusCode().value());
            logs.assertClean("client agent builder: java.lang.IllegalStateException");
        }
    }
}
