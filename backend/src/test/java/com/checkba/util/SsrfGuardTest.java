// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 锁定 SSRF 目标校验：出站抓取的 URL 由 LLM/前端给出，必须挡住内网与云元数据。
 */
class SsrfGuardTest {

    @Test
    void blocksLoopbackInEveryNotation() {
        // 字符串匹配挡不住这些写法，所以校验必须落在解析后的 IP 上
        assertNotNull(SsrfGuard.rejectIfBlocked("http://127.0.0.1:9696/api/admin/config"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://localhost:9696/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[::1]/"));
        // 127.0.0.1 的十进制整数写法
        assertNotNull(SsrfGuard.rejectIfBlocked("http://2130706433/"));
    }

    @Test
    void blocksCloudMetadataEndpoints() {
        // AWS/GCP/Azure 元数据，取实例凭证
        assertNotNull(SsrfGuard.rejectIfBlocked("http://169.254.169.254/latest/meta-data/"));
        // 阿里云元数据在 100.64.0.0/10，Java 的 isSiteLocalAddress 不覆盖这段
        assertNotNull(SsrfGuard.rejectIfBlocked("http://100.100.100.200/latest/meta-data/"));
    }

    @Test
    void blocksPrivateRanges() {
        assertNotNull(SsrfGuard.rejectIfBlocked("http://10.0.0.5/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://172.16.3.9/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://192.168.1.1/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://0.0.0.0/"));
    }

    @Test
    void blocksNonHttpSchemes() {
        assertNotNull(SsrfGuard.rejectIfBlocked("file:///etc/passwd"));
        assertNotNull(SsrfGuard.rejectIfBlocked("gopher://127.0.0.1:9696/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("ftp://example.com/"));
    }

    @Test
    void rejectsMalformedInput() {
        assertNotNull(SsrfGuard.rejectIfBlocked("not a url"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://"));
    }

    @Test
    void allowsOrdinaryPublicHost() {
        // 公网地址直接给 IP，避免测试依赖 DNS
        assertNull(SsrfGuard.rejectIfBlocked("https://93.184.216.34/"));
        assertNull(SsrfGuard.rejectIfBlocked("http://8.8.8.8/"));
    }

    @Test
    void blocksIpv4CompatibleNat64AndThisNetworkAddresses() {
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[::127.0.0.1]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[::ffff:127.0.0.1]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[64:ff9b::127.0.0.1]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[64:ff9b::a9fe:a9fe]/latest/meta-data/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[64:ff9b::10.0.0.5]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://0.1.2.3/"));
    }

    @Test
    void stillAllowsPublicIpv6Nat64AndProxyFakeIp() {
        assertNull(SsrfGuard.rejectIfBlocked("http://[2606:4700:4700::1111]/"));
        // DNS64 网络里公网站点就解析成这样
        assertNull(SsrfGuard.rejectIfBlocked("http://[64:ff9b::8.8.8.8]/"));
        // 代理软件的 fake-IP 段
        assertNull(SsrfGuard.rejectIfBlocked("http://198.18.0.7/"));
        assertNull(SsrfGuard.rejectIfBlocked("http://198.19.255.1/"));
    }

    @Test
    void normalizeKeepsLegalUrlsLegalAndNeverChangesTheHost() {
        for (String tail : new String[]{"plain?a=1|2", "c?c={type:'bar'}", "x?ids[]=1&b=[2]", "a|b/{c}.png"}) {
            String url = "https://93.184.216.34/" + tail;
            assertNull(SsrfGuard.rejectIfBlocked(SsrfGuard.normalize(url)), url);
            assertNotNull(SsrfGuard.rejectIfBlocked(SsrfGuard.normalize(url.replace("93.184.216.34", "127.0.0.1"))), url);
        }
        for (String host : new String[]{"127.1", "0x7f.1", "2130706433", "localhost", "[::1]", "[::ffff:7f00:1]", "a@127.0.0.1"}) {
            assertNotNull(SsrfGuard.rejectIfBlocked(SsrfGuard.normalize("http://" + host + "/?a=1|2")), host);
        }
        // HttpUrl.uri() 会把主机名里的 | 删掉；不能拿删过的主机名去过闸、却去连没删的那个
        assertNotNull(SsrfGuard.rejectIfBlocked(SsrfGuard.normalize("http://8.8.8|.8/")));
        assertEquals("not a url", SsrfGuard.normalize("not a url"));
    }

    @Test
    void checkReturnsTheAddressesItVerifiedAndResolvesOnce() throws Exception {
        java.net.InetAddress open = java.net.InetAddress.getByName("93.184.216.34");
        java.net.InetAddress inside = java.net.InetAddress.getByName("10.0.0.5");
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        SsrfGuard.Target ok = SsrfGuard.check("http://a.test/", h -> {
            lookups.incrementAndGet();
            return new java.net.InetAddress[]{open};
        });
        assertNull(ok.refusal());
        assertEquals(java.util.List.of(open), ok.addresses());
        assertEquals(1, lookups.get());
        SsrfGuard.Target mixed = SsrfGuard.check("http://a.test/", h -> new java.net.InetAddress[]{open, inside});
        assertNotNull(mixed.refusal());
        assertTrue(mixed.addresses().isEmpty());
    }

    @Test
    void aSlowResolverIsAbandonedAtTheDeadline() {
        long start = System.nanoTime();
        SsrfGuard.Target t = SsrfGuard.check("http://a.test/", h -> SsrfGuard.resolveWithin(h, 200_000_000L, name -> {
            Thread.sleep(5_000);
            return new java.net.InetAddress[]{java.net.InetAddress.getByName("93.184.216.34")};
        }));
        assertTrue(t.refusal().contains("cannot resolve"), t.refusal());
        assertTrue(System.nanoTime() - start < 2_500_000_000L);
    }

    @Test
    void blocksLocalhostByNameWithoutAskingTheResolver() {
        // Chromium 不经 DNS 直连回环：解析器给出公网地址也不能放
        for (String host : new String[]{"localhost", "LOCALHOST", "localhost.", "a.localhost", "a.b.LocalHost."}) {
            assertNotNull(SsrfGuard.check("http://" + host + "/", h -> new java.net.InetAddress[]{
                    java.net.InetAddress.getByName("8.8.8.8")}).refusal(), host);
        }
        assertNull(SsrfGuard.check("http://notlocalhost/", h -> new java.net.InetAddress[]{
                java.net.InetAddress.getByName("8.8.8.8")}).refusal());
    }

    @Test
    void blocksReservedAndTransitionRanges() {
        assertNotNull(SsrfGuard.rejectIfBlocked("http://240.0.0.1/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://255.255.255.255/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[2002:7f00:1::]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[2002:a9fe:a9fe::1]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[2002:0a00:0005::1]/"));
        assertNotNull(SsrfGuard.rejectIfBlocked("http://[64:ff9b:1::8.8.8.8]/"));
        // 6to4 映射到公网的照旧
        assertNull(SsrfGuard.rejectIfBlocked("http://[2002:808:808::1]/"));
    }
}
