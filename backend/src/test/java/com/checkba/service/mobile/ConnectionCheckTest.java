// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.CompanyNetwork;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 「检查连接」要说得出是哪一种原因，说不出的不乱猜（dev-board#1918）。 */
class ConnectionCheckTest {

    @TempDir Path dir;

    @Test
    @DisplayName("连得上：404 也算；5xx 说服务有问题；请求里没有身份信息")
    void reachesTheServers() throws Exception {
        List<String> headers = new CopyOnWriteArrayList<>();
        HttpServer up = server(404, headers);
        HttpServer down = server(503, headers);
        try {
            assertEquals(List.of(Map.of("address", at(up), "result", "ok"), Map.of("address", at(down), "result", "serverTrouble")),
                    ConnectionCheck.run(List.of("http://" + at(up), "http://" + at(down))));
            assertEquals(2, headers.size());
            for (String sent : headers) assertTrue(!sent.contains("authorization") && !sent.contains("cookie") && !sent.contains("x-"), sent);
        } finally {
            up.stop(0);
            down.stop(0);
        }
    }

    @Test
    @DisplayName("代理要密码、代理不放行，分得开")
    void tellsTheProxyAnswersApart() throws Exception {
        try (CompanyNetwork.PasswordProxy proxy = new CompanyNetwork.PasswordProxy()) {
            assertEquals("proxyPassword", resultFor("https://relay.example.test"));
            proxy.answer = "403 Forbidden";
            assertEquals("blocked", resultFor("https://relay.example.test"));
            assertEquals(2, proxy.asked.get());
        }
    }

    @Test
    @DisplayName("公司网络换了证书：不放行，并说明原因")
    void saysTheNetworkInspectsHttps() throws Exception {
        HttpsServer inspected = CompanyNetwork.inspectingServer(dir);
        try {
            assertEquals("inspected", resultFor("https://localhost:" + inspected.getAddress().getPort()));
        } finally {
            inspected.stop(0);
        }
    }

    @Test
    @DisplayName("连不上又说不出原因：不乱猜；地址默认端口写全")
    void aPlainOutage() throws Exception {
        int unused;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            unused = s.getLocalPort();
        }
        assertEquals("unreachable", resultFor("http://127.0.0.1:" + unused));
        try (CompanyNetwork.PasswordProxy proxy = new CompanyNetwork.PasswordProxy()) {
            assertEquals("relay.example.test:443", ConnectionCheck.run(List.of("https://relay.example.test")).get(0).get("address"));
        }
    }

    private static String resultFor(String url) {
        return ConnectionCheck.run(List.of(url)).get(0).get("result");
    }

    private static String at(HttpServer server) {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpServer server(int status, List<String> headers) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            headers.add(String.join(",", ex.getRequestHeaders().keySet()).toLowerCase());
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
        return server;
    }
}
