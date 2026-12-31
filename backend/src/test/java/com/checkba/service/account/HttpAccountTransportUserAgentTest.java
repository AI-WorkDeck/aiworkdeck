// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 账户请求带产品版本：User-Agent 只有产品名、版本与组件名，且恰好一个。 */
class HttpAccountTransportUserAgentTest {

    private static final String VERSION_PROPERTY = "awd.app.version";

    private final List<List<String>> seen = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String url;
    private String versionBefore;

    @BeforeEach
    void start() throws Exception {
        versionBefore = System.getProperty(VERSION_PROPERTY);
        System.setProperty(VERSION_PROPERTY, "1.2.3");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(ex.getRequestHeaders().get("User-Agent"));
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/me";
    }

    @AfterEach
    void stop() {
        server.stop(0);
        if (versionBefore == null) System.clearProperty(VERSION_PROPERTY);
        else System.setProperty(VERSION_PROPERTY, versionBefore);
    }

    @Test
    void jsonAndMultipartRequestsCarryTheProductUserAgent() {
        HttpAccountTransport transport = new HttpAccountTransport();
        assertEquals(200, transport.send("GET", url, "awdk_x", null).status());
        assertEquals(200, transport.send("POST", url, null, "{}").status());
        assertEquals(200, transport.sendMultipart("POST", url, "awdk_x",
                new AccountTransport.Multipart("file", "a.png", "image/png", new byte[]{1})).status());

        List<String> expected = List.of("AIWorkDeck/1.2.3 (account)");
        assertEquals(List.of(expected, expected, expected), seen);
    }
}
