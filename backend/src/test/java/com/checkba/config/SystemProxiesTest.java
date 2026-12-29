// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Windows 的系统代理不会自动豁免本机地址，得我们自己豁免（dev-board#1918）。 */
class SystemProxiesTest {

    private static final Proxy CORP = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example.test", 8080));

    @Test
    @DisplayName("本机服务直连，其余照系统设置")
    void thisComputerIsNeverSentToTheProxy() {
        AtomicInteger failures = new AtomicInteger();
        ProxySelector selector = SystemProxies.directToThisComputer(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return List.of(CORP);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException e) {
                failures.incrementAndGet();
            }
        });
        for (String local : List.of("http://127.0.0.1:5269/", "http://127.8.8.8/", "http://localhost:11434/api",
                "http://LOCALHOST/", "http://[::1]:5269/", "http://[0:0:0:0:0:0:0:1]/", "http://0.0.0.0:80/")) {
            assertEquals(List.of(Proxy.NO_PROXY), selector.select(URI.create(local)), local);
        }
        for (String remote : List.of("https://relay.example.test/", "http://192.168.1.8/", "https://localhost.example.test/",
                "https://127.0.0.1.example.test/")) {
            assertEquals(List.of(CORP), selector.select(URI.create(remote)), remote);
        }
        selector.connectFailed(URI.create("https://relay.example.test/"), CORP.address(), new IOException());
        assertEquals(1, failures.get());
    }
}
