// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Windows 的系统代理不会自动豁免本机地址，得我们自己豁免（dev-board#1918）。 */
class SystemProxiesTest {

    private static final Proxy CORP = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example.test", 8080));

    private final Map<String, String> before = new HashMap<>();

    /** Mac 上 JVM 启动时会把系统代理写进这几个属性，测试不能受开发机的设置影响。 */
    @BeforeEach
    void noProxySetByHand() {
        for (String name : List.of("http.proxyHost", "https.proxyHost", "socksProxyHost")) before.put(name, System.clearProperty(name));
    }

    @AfterEach
    void restore() {
        before.forEach((name, value) -> {
            if (value == null) System.clearProperty(name);
            else System.setProperty(name, value);
        });
    }

    @Test
    @DisplayName("本机服务直连，其余照系统设置")
    void thisComputerIsNeverSentToTheProxy() {
        AtomicInteger failures = new AtomicInteger();
        ProxySelector selector = corp(failures);
        for (String local : List.of("http://127.0.0.1:5269/", "http://127.8.8.8/", "http://localhost:11434/api",
                "http://LOCALHOST/", "http://[::1]:5269/", "http://[0:0:0:0:0:0:0:1]/", "http://0.0.0.0:80/",
                "http://[::ffff:127.0.0.1]/", "http://[::ffff:127.0.0.1]:5269/", "http://[::ffff:7f00:1]/",
                "http://[::FFFF:7F00:1]:5269/", "http://[0:0:0:0:0:ffff:127.8.8.8]/")) {
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create(local)), local);
        }
        for (String remote : List.of("https://relay.example.test/", "https://localhost.example.test/",
                "https://127.0.0.1.example.test/",
                "http://[::ffff:8.8.8.8]/", "http://[::ffff:808:808]:5269/", "http://[::ffff:126.255.255.255]/", "http://[::ffff:128.0.0.1]/")) {
            assertEquals(List.of(CORP), selector.select(URI.create(remote)), remote);
        }
        selector.connectFailed(URI.create("https://relay.example.test/"), CORP.address(), new IOException());
        assertEquals(1, failures.get());
    }

    /** 用产品同款客户端连真实的本机服务：代理会回 407（dev-board#1918 复核 R5）。 */
    @Test
    @DisplayName("本机地址写成 IPv4 映射的 IPv6，真实请求不经过代理")
    void aMappedLoopbackAddressReachesTheLocalServiceItself() throws Exception {
        HttpServer service = answering(200);
        HttpServer proxy = answering(407);
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                    .proxy(SystemProxies.directToLocalNetwork(ProxySelector.of(proxy.getAddress()))).build();
            for (String host : List.of("127.0.0.1", "[::ffff:127.0.0.1]", "[::ffff:7f00:1]")) {
                URI uri = URI.create("http://" + host + ":" + service.getAddress().getPort() + "/");
                HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build();
                assertEquals(200, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), host);
            }
            // 代理确实在用：映射的公网地址交给它，不会真的连出去
            HttpRequest other = HttpRequest.newBuilder(URI.create("http://[::ffff:8.8.8.8]/")).timeout(Duration.ofSeconds(10)).build();
            assertEquals(407, client.send(other, HttpResponse.BodyHandlers.discarding()).statusCode());
        } finally {
            service.stop(0);
            proxy.stop(0);
        }
    }

    private static HttpServer answering(int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    @DisplayName("局域网里的地址直连；带点的内部域名和公网地址照系统设置")
    void theLocalNetworkIsReachedDirectly() {
        ProxySelector selector = corp(new AtomicInteger());
        for (String lan : List.of("http://10.0.0.8:11434/", "http://172.16.0.1/", "http://172.31.255.254/", "http://192.168.1.8:8000/v1",
                "http://169.254.10.20/", "http://[fd12:3456::8]:11434/", "http://[fc00::1]/", "http://[fe80::1]/",
                "http://[fe80::1%nosuchcard]:11434/", "http://[::ffff:192.168.1.8]/", "http://mac-studio.local:11434/",
                "http://Mac-Studio.LOCAL./", "http://gpu-server:11434/v1", "https://gpu-server/")) {
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create(lan)), lan);
        }
        for (String other : List.of("http://172.15.0.1/", "http://172.32.0.1/", "http://11.0.0.1/", "http://192.169.1.1/",
                "http://169.253.0.1/", "http://8.8.8.8/", "http://[2001:db8::1]/", "http://[fc::1]/", "http://llm.corp.example/",
                "http://10.0.0.8.example.test/", "http://local.example.test/", "http://notlocal.example/")) {
            assertEquals(List.of(CORP), selector.select(URI.create(other)), other);
        }
    }

    /** 134744072 就是 8.8.8.8：没有点也不是主机名（dev-board#1918 复核 R4）。 */
    @Test
    @DisplayName("用数字写的 IP 按真实地址判断，拿不准的照系统设置")
    void addressesWrittenInNumbersAreJudgedByTheRealAddress() {
        ProxySelector selector = corp(new AtomicInteger());
        for (String direct : List.of(
                // 十进制整数：10.0.0.0、10.255.255.255、172.16.0.0、172.31.255.255、192.168.0.0、192.168.255.255、169.254.0.0
                "167772160", "184549375", "2886729728", "2887778303", "3232235520", "3232301055", "2851995648",
                // 十六进制、八进制
                "0x0a000008", "0XC0A80108", "0xc0.0xa8.0x1.0x8", "0300.0250.1.8", "030052000410",
                // 两段、三段
                "10.8", "10.0.8", "172.16.257", "192.168.264", "192.0xa80108",
                // 前导 0：十进制和八进制读出来都在局域网
                "10.0.0.010", "10.0.0.08",
                // 本机
                "2130706433", "0x7f000001", "127.1", "127.0.1", "017700000001", "0", "0x0",
                // 真正不带点的主机名
                "gpu1", "10g-nas", "0xgpu", "beef", "x10")) {
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://" + direct + ":11434/v1")), direct);
        }
        for (String other : List.of(
                // 公网地址；紧挨着私有网段两侧的
                "134744072", "0x08080808", "01002004010", "8.8", "8.8.2056", "0x8.8.8.8", "4294967295",
                "167772159", "184549376", "2886729727", "2887778304", "3232235519", "3232301056", "2851995647", "2852061184",
                "172.2097152", "192.11075584", "1", "3090",
                // 前导 0：两种读法一个在局域网、一个在公网
                "010.0.0.1", "012.0.0.8", "0177.0.0.1", "01200000010",
                // 不是有效的地址
                "4294967296", "99999999999999999999999999", "0x", "0x1ffffffff", "10.16777216", "10.0.65536", "10.0.0.256",
                "256.1", "09.", "10.0.0.8.", "10.0.0.0.8")) {
            assertEquals(List.of(CORP), selector.select(URI.create("http://" + other + ":11434/v1")), other);
        }
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://10.8/")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://me@10.8/")));
        assertEquals(List.of(CORP), selector.select(URI.create("http://10.8@8.8/")));
    }

    @Test
    @DisplayName("启动参数里点名的代理，局域网地址照用")
    void aProxySetByHandIsKept() {
        System.setProperty("http.proxyHost", "proxy.example.test");
        ProxySelector selector = corp(new AtomicInteger());
        assertEquals(List.of(CORP), selector.select(URI.create("http://192.168.1.8/")));
        assertEquals(List.of(CORP), selector.select(URI.create("http://3232235784/")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://127.0.0.1:5269/")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://2130706433:5269/")));
    }

    private static ProxySelector corp(AtomicInteger failures) {
        return SystemProxies.directToLocalNetwork(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return List.of(CORP);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException e) {
                failures.incrementAndGet();
            }
        });
    }
}
