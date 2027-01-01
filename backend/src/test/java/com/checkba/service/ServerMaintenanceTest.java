// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.service.account.HttpAccountTransport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3198: a remote server under maintenance, as the desktop backend sees it. */
class ServerMaintenanceTest {

    private static final String UNTIL = "{\"code\":503,\"maintenance\":{\"until\":\"2027-01-03T01:40:00+08:00\"},\"message\":\"x\"}";

    private HttpServer server;
    private String url;
    private volatile int status = 503;
    private volatile String body = UNTIL;
    private final AtomicInteger readyAsked = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        ServerMaintenance.reset();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().equals("/api/health/ready")) {
                readyAsked.incrementAndGet();
                assertNull(exchange.getRequestHeaders().getFirst("Authorization"), "the probe carries no credentials");
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ServerMaintenance.reset();
    }

    @Test
    void onlyA503WithAMaintenanceObjectCounts() {
        assertTrue(ServerMaintenance.in(503, UNTIL));
        assertTrue(ServerMaintenance.in(503, ServerMaintenance.BODY));
        assertFalse(ServerMaintenance.in(401, UNTIL));
        assertFalse(ServerMaintenance.in(502, UNTIL));
        assertFalse(ServerMaintenance.in(503, "{\"maintenance\":true}"));
        assertFalse(ServerMaintenance.in(503, "<html>maintenance</html>"));
        assertFalse(ServerMaintenance.in(503, null));
    }

    @Test
    void anAccountCallMarksTheServerAndTheNextNormalAnswerClearsIt() {
        var transport = new HttpAccountTransport();
        transport.send("GET", url + "/api/account/me", "k", null);
        assertEquals("2027-01-03T01:40+08:00", ServerMaintenance.current().get("until"));

        status = 502;
        body = "bad gateway";
        transport.send("GET", url + "/api/account/me", "k", null);
        assertNotNull(ServerMaintenance.current(), "a proxy error does not say the server is back");

        status = 401;
        body = "{}";
        transport.send("GET", url + "/api/account/me", "k", null);
        assertNull(ServerMaintenance.current());
    }

    @Test
    void anUnknownTimeOnOneServerMakesTheWholeTimeUnknown() {
        ServerMaintenance.note("https://a.example.test/x", 503, UNTIL);
        ServerMaintenance.note("https://b.example.test/x", 503, ServerMaintenance.BODY);
        assertTrue(ServerMaintenance.current().containsKey("until"));
        assertNull(ServerMaintenance.current().get("until"));
        ServerMaintenance.note("https://b.example.test/y", 200, "{}");
        assertNotNull(ServerMaintenance.current().get("until"));
    }

    @Test
    void aFailedGitConnectionAsksTheSameServerOnce() {
        ServerMaintenance.check(url + "/git/1.git");
        assertNotNull(ServerMaintenance.current());
        ServerMaintenance.check(url);
        assertEquals(1, readyAsked.get());
    }

    @Test
    void anOrdinaryFailureIsNotMaintenance() {
        body = "{\"status\":\"DOWN\"}";
        ServerMaintenance.check(url);
        assertNull(ServerMaintenance.current());
        ServerMaintenance.check("ftp://example.test");
        ServerMaintenance.check(null);
    }

    /** A proxy that limits how often one address may call also answers 503, with an ordinary web page. */
    @Test
    void aRateLimitPageIsNotMaintenance() {
        body = "<html>\r\n<head><title>503 Service Temporarily Unavailable</title></head>\r\n<body>\r\n"
                + "<center><h1>503 Service Temporarily Unavailable</h1></center>\r\n<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n";
        assertFalse(ServerMaintenance.in(503, body));
        new HttpAccountTransport().send("POST", url + "/api/auth/awdk-login", "k", "{}");
        assertNull(ServerMaintenance.current());
        ServerMaintenance.check(url);
        assertEquals(1, readyAsked.get());
        assertNull(ServerMaintenance.current());
    }

    @Test
    void theMessageIsNotTakenForAnExpiredSignIn() {
        // The page signs people out on these words, see AccountService#requireKey
        for (String word : new String[]{"登录", "未授权", "请先"}) assertFalse(ServerMaintenance.text().contains(word));
    }
}
