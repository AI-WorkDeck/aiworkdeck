// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import okhttp3.HttpUrl;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * 出站请求的目标校验，防 SSRF。
 *
 * 用在「URL 由不可信方给出」的出站抓取上：AI 工具的 browse_url 由模型填 URL，
 * 而模型读的文档正文、网页内容都可能带注入指令；浏览器面板/预览类接口的 URL 同理。
 * 服务端发起的请求天然带着内网身份，能打到 127.0.0.1 上的管理端口、
 * 内网服务，以及云厂商的 169.254.169.254 元数据接口（可换取实例凭证）。
 *
 * 校验按解析后的 IP 判断而非字符串匹配：单看主机名挡不住 127.0.0.1 的各种写法
 * （0x7f.1、十进制整数、指向内网的公网域名等）。调用方还必须在跳转时重新校验，
 * 否则一个 302 就绕过了首次检查。
 */
public final class SsrfGuard {

    private SsrfGuard() {}

    /** {@code refusal} 非 null 即拒绝；放行时 {@code addresses} 是校验过的那一组地址，连接要钉在它们上面。 */
    public record Target(String refusal, List<InetAddress> addresses) {}

    interface Resolver {
        InetAddress[] resolve(String host) throws Exception;
    }

    /** 目标不允许访问时返回原因；允许则返回 null。 */
    public static String rejectIfBlocked(String url) {
        return check(url, InetAddress::getAllByName).refusal();
    }

    /** 同 {@link #rejectIfBlocked}，但解析限时，并交回校验过的地址（防 DNS 重绑定：不要再解析第二次）。 */
    public static Target check(String url, long timeoutNanos) {
        return check(url, host -> resolveWithin(host, timeoutNanos, InetAddress::getAllByName));
    }

    /**
     * 过闸之前先归一化：OkHttp 与浏览器保留 {@code | { } [ ]} 这类字符，java.net.URI 遇到就抛，
     * 合法的公网地址会被当成 malformed。认不出来的原样返回，由闸去拒。
     */
    public static String normalize(String url) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) return url;
        try {
            URI uri = parsed.uri();
            // uri() 会从主机名里删掉 | { } 之类：那样校验的就不是要去连的主机了，按原样交给闸去拒
            String host = uri.getHost();
            if (host == null || !host.replace("[", "").replace("]", "").equals(parsed.host())) return url;
            return uri.toString();
        } catch (RuntimeException e) {
            return url;
        }
    }

    /** 系统解析器不响应中断，只能放到守护线程里等，到点就不等了。 */
    static InetAddress[] resolveWithin(String host, long timeoutNanos, Resolver resolver) throws Exception {
        FutureTask<InetAddress[]> task = new FutureTask<>(() -> resolver.resolve(host));
        Thread thread = new Thread(task, "ssrf-guard-dns");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private static Target refuse(String reason) {
        return new Target(reason, List.of());
    }

    private static Target refuseInternal(String host) {
        return refuse("Error: refusing to fetch internal or private address (host '" + host + "').");
    }

    static Target check(String url, Resolver resolver) {
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            return refuse("Error: malformed URL.");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return refuse("Error: only http/https URLs are allowed.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return refuse("Error: URL has no host.");
        }
        // Chromium 不经 DNS 就把这两类名字连到回环，解析器却可能说不存在或给出别的地址
        String name = host.toLowerCase(java.util.Locale.ROOT).replaceFirst("\\.$", "");
        if (name.equals("localhost") || name.endsWith(".localhost")) {
            return refuseInternal(host);
        }
        final InetAddress[] resolved;
        try {
            resolved = resolver.resolve(host);
        } catch (Exception e) {
            return refuse("Error: cannot resolve host '" + host + "'.");
        }
        // 任何一个解析结果落在内网就整体拒绝：多 A 记录里混一条 127.0.0.1 是常见绕过手法
        for (InetAddress addr : resolved) {
            if (isBlocked(addr)) {
                return refuseInternal(host);
            }
        }
        return new Target(null, List.of(resolved));
    }

    private static final byte[] NAT64_PREFIX = {0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 0, 0, 0, 0, 0, 0, 0};

    private static final byte[] LOCAL_NAT64_PREFIX = {0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 1};

    private static boolean startsWith(byte[] address, byte[] prefix) {
        return Arrays.equals(address, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static boolean isBlockedV4(byte[] address, int from) {
        try {
            return isBlocked(InetAddress.getByAddress(Arrays.copyOfRange(address, from, from + 4)));
        } catch (UnknownHostException e) {
            return true;
        }
    }

    private static boolean isBlocked(InetAddress addr) {
        if (addr.isLoopbackAddress()      // 127.0.0.0/8, ::1
                || addr.isLinkLocalAddress()  // 169.254.0.0/16（含云元数据 169.254.169.254）, fe80::/10
                || addr.isSiteLocalAddress()  // 10/8, 172.16/12, 192.168/16
                || addr.isAnyLocalAddress()   // 0.0.0.0, ::
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 16) {
            // IPv6 唯一本地地址 fc00::/7，Java 的 isSiteLocalAddress 不覆盖
            if ((b[0] & 0xFE) == 0xFC) return true;
            // IPv4 兼容地址 ::a.b.c.d（::/96，已废弃，没有公网用途）
            if (startsWith(b, new byte[12])) return true;
            // NAT64 64:ff9b::/96：真正的目标是末尾 4 字节的 IPv4，公网的照样放行（DNS64 网络靠它）
            if (startsWith(b, NAT64_PREFIX)) return isBlockedV4(b, 12);
            // 64:ff9b:1::/48 本地用途 NAT64（RFC 8215），按定义就不是公网
            if (startsWith(b, LOCAL_NAT64_PREFIX)) return true;
            // 6to4 2002::/16：第 3–6 字节是目标 IPv4
            if (b[0] == 0x20 && b[1] == 0x02) return isBlockedV4(b, 2);
            return false;
        }
        if (b.length == 4) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            // 0.0.0.0/8「本网络」，部分系统会连到本机
            if (first == 0) return true;
            // 198.18.0.0/15 刻意不拦：代理软件的 fake-IP 模式把所有公网域名都解析到这一段
            // 100.64.0.0/10 运营商级 NAT，部分云厂商在此段放内部服务
            if (first == 100 && second >= 64 && second <= 127) return true;
            // 192.0.0.0/24 IETF 协议专用
            if (first == 192 && second == 0 && (b[2] & 0xFF) == 0) return true;
            // 240.0.0.0/4 保留段与广播地址
            if (first >= 240) return true;
        }
        return false;
    }
}
