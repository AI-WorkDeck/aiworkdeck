// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.pack.BuildProfile;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Clean Enterprise Build: the pptx client never probes the network (dev-board#1941). */
class PptxServiceClientCleanBuildTest {

    @AfterEach
    void standardProfile() {
        System.clearProperty(BuildProfile.PROPERTY);
    }

    @Test
    @DisplayName("clean: never healthy and sends no request, even when something answers on the port")
    void neverHealthyAndNeverProbes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int[] hits = {0};
        server.createContext("/health", ex -> { hits[0]++; ex.sendResponseHeaders(200, -1); ex.close(); });
        server.start();
        try {
            PptxServiceClient client = new PptxServiceClient();
            client.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            client.setTimeoutSeconds(5);
            System.setProperty(BuildProfile.PROPERTY, "clean");
            assertFalse(client.isHealthy());
            assertEquals(0, hits[0], "no request may leave for an excluded sidecar");
            System.clearProperty(BuildProfile.PROPERTY);
            if (System.getenv(BuildProfile.ENV) == null) {
                assertTrue(client.isHealthy(), "the same stub answers in the standard build");
                assertEquals(1, hits[0]);
            }
        } finally {
            server.stop(0);
        }
    }
}
