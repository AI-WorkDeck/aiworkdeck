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
}
