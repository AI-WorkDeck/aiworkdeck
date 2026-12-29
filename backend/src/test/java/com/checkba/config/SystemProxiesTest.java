// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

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
                "http://LOCALHOST/", "http://[::1]:5269/", "http://[0:0:0:0:0:0:0:1]/", "http://0.0.0.0:80/")) {
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create(local)), local);
        }
        for (String remote : List.of("https://relay.example.test/", "https://localhost.example.test/",
                "https://127.0.0.1.example.test/")) {
            assertEquals(List.of(CORP), selector.select(URI.create(remote)), remote);
        }
        selector.connectFailed(URI.create("https://relay.example.test/"), CORP.address(), new IOException());
        assertEquals(1, failures.get());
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

    @Test
    @DisplayName("启动参数里点名的代理，局域网地址照用")
    void aProxySetByHandIsKept() {
        System.setProperty("http.proxyHost", "proxy.example.test");
        ProxySelector selector = corp(new AtomicInteger());
        assertEquals(List.of(CORP), selector.select(URI.create("http://192.168.1.8/")));
        assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create("http://127.0.0.1:5269/")));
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
