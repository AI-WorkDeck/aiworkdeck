// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.service.ServerMaintenance;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3198: 502 means that the website took the request and its answer was lost. */
class LostAnswerTest {
    @Test
    void aLostAnswerToAChangeIsReportedAsPossiblyDoneAndNotSentAgain() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            asked.incrementAndGet();
            exchange.sendResponseHeaders(502, -1);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/me";
            var transport = new HttpAccountTransport();
            var changed = AccountException.serverDown(transport.send("POST", url, "k", "{}"));
            assertEquals(1, asked.get());
            assertEquals(AccountException.REASON_MAYBE_PROCESSED, changed.getReason());
            assertEquals(AccountException.Kind.NETWORK, changed.getKind());
            // The page signs people out on the first three words
            for (String word : new String[]{"登录", "未授权", "请先", "维护"}) assertFalse(changed.getMessage().contains(word));
            assertNull(AccountException.serverDown(transport.send("GET", url, "k", null)).getReason());
            assertNull(ServerMaintenance.current(), "a lost answer is not maintenance");
        } finally {
            server.stop(0);
        }
    }

    /** Sent and never answered is not the same as never sent: only the first may still be stored later. */
    @Test
    void aRequestThatWasSentAndNeverAnsweredIsToldApartFromOneThatWasNeverSent() throws Exception {
        var transport = new HttpAccountTransport();
        String url;
        try (var silent = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            url = "http://127.0.0.1:" + silent.getLocalPort() + "/api/account/team/usage";
            Thread hangUp = new Thread(() -> {
                try (var s = silent.accept()) {
                    s.getInputStream().read(new byte[4096]);
                } catch (java.io.IOException ignored) { }
            });
            hangUp.start();
            var sent = transport.send("POST", url, "k", "{}");
            assertTrue(sent.networkFailure());
            assertTrue(sent.maybeProcessed());
        }
        var neverSent = transport.send("POST", url, "k", "{}");
        assertTrue(neverSent.networkFailure());
        assertFalse(neverSent.maybeProcessed());
    }
}
