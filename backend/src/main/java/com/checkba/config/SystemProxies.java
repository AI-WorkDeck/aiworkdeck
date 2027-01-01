// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Windows 上让后端的出站请求跟随系统代理（手动设置与 PAC 脚本，运行中改了也跟着变）。
 *
 * <p>JVM 在 Windows 上默认不看系统代理，全部直连（dev-board#1918 在 Windows 上实测）；macOS 会在启动时自己读，不归这里管。
 * 打开 JVM 的开关还不够：走系统设置时 JVM 自带的「本机地址直连」不再生效，发往 127.0.0.1 本机服务的请求也会被送去代理，
 * 例外清单写了 {@code <local>} 也一样，所以再包一层。
 *
 * <p>局域网里的地址（自己配的模型多半在这里）也照改动前直接连：代理通常连不到，原来能用的会断。只看写出来的地址：
 * 私有网段和链路本地的 IP、{@code .local}、不带点的主机名。带点的内部域名看不出在不在局域网，仍跟随系统代理和它的例外名单。
 * 用数字写的 IP（十进制整数、十六进制、八进制、不足四段的简写）按真实地址算，拿不准的也跟随系统代理。
 */
public final class SystemProxies {

    private static final String FOLLOW = "java.net.useSystemProxies";
    /** 用数字写的地址，写法对不对另说：134744072、0x08080808、10.8、0300.0250.1.8。 */
    private static final Pattern NUMBERS = Pattern.compile("(0[xX][0-9a-fA-F]*+|\\d++)(\\.(0[xX][0-9a-fA-F]*+|\\d*+))*+");

    private SystemProxies() {
    }

    /**
     * 必须是 {@code main} 的第一件事：开关只在 {@link ProxySelector} 首次初始化时读一次，而 HttpClient 在创建时就把选择器定下来。
     * 显式传了 {@code -Djava.net.useSystemProxies=false} 的照办。
     */
    public static void followOnWindows() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) return;
        if (System.getProperty(FOLLOW) == null) System.setProperty(FOLLOW, "true");
        if (Boolean.getBoolean(FOLLOW)) ProxySelector.setDefault(directToLocalNetwork(ProxySelector.getDefault()));
    }

    static ProxySelector directToLocalNetwork(ProxySelector system) {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                String host = host(uri);
                boolean direct = isThisComputer(host) || isLocalNetwork(host) && !proxySetByHand(uri);
                return direct ? List.of(Proxy.NO_PROXY) : system.select(uri);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException e) {
                system.connectFailed(uri, sa, e);
            }
        };
    }

    /** 10.8 这类不足四段的写法，{@link URI#getHost()} 返回 null，从 authority 里取。 */
    private static String host(URI uri) {
        if (uri.getHost() != null || uri.getRawAuthority() == null) return uri.getHost();
        String host = uri.getRawAuthority().replaceFirst("^.*@", "").replaceFirst(":\\d*$", "");
        return NUMBERS.matcher(host).matches() ? host : null;
    }

    /** 只看写出来的地址，不做域名解析。 */
    private static boolean isThisComputer(String host) {
        if (host == null) return false;
        if (NUMBERS.matcher(host).matches()) return everyReading(host, ip -> ip.isLoopbackAddress() || ip.isAnyLocalAddress());
        InetAddress ip = ipv6(host);
        return host.equalsIgnoreCase("localhost") || ip != null && ip.isLoopbackAddress();
    }

    /** 启动参数里点名的代理照用，JVM 自己会先看它、再看系统设置。 */
    private static boolean proxySetByHand(URI uri) {
        return System.getProperty(uri.getScheme() + ".proxyHost") != null || System.getProperty("socksProxyHost") != null;
    }

    private static boolean isLocalNetwork(String host) {
        if (host == null) return false;
        if (NUMBERS.matcher(host).matches()) return everyReading(host, ip -> ip.isSiteLocalAddress() || ip.isLinkLocalAddress());
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (!h.startsWith("[")) return !h.contains(".") || h.endsWith(".local");
        InetAddress ip = ipv6(h);
        return ip != null && (ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                || ip instanceof Inet6Address && (ip.getAddress()[0] & 0xfe) == 0xfc);
    }

    /** 方括号里的地址，不是这种写法返回 null。映射写法（[::ffff:127.0.0.1]）读出来就是那个 IPv4 地址。 */
    private static InetAddress ipv6(String host) {
        if (!host.startsWith("[")) return null;
        try {
            // 写成 IP 的不会触发域名解析；网卡名（%en0）与判断无关，本机没有那块网卡时还会报错，去掉
            return InetAddress.getByName(host.substring(1, host.length() - 1).replaceFirst("%.*", ""));
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /**
     * 前导 0 有两种读法：Java 当十进制，多数系统工具当八进制。能读成地址的读法都符合才算；一种都读不成的不算。
     * 不交给 {@link InetAddress#getByName}：它认不出的写法会拿去做域名解析。
     */
    private static boolean everyReading(String host, Predicate<InetAddress> test) {
        List<InetAddress> readings = Stream.of(ipv4(host, 8), ipv4(host, 10)).filter(Objects::nonNull).toList();
        return !readings.isEmpty() && readings.stream().allMatch(test);
    }

    /** 一到四段，最后一段占满剩下的字节；读不成地址返回 null。 */
    private static InetAddress ipv4(String host, int leadingZeroRadix) {
        String[] parts = host.split("\\.", -1);
        if (parts.length > 4) return null;
        try {
            long value = 0;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i].toLowerCase(Locale.ROOT);
                long n = part.startsWith("0x") ? Long.parseLong(part.substring(2), 16)
                        : Long.parseLong(part, part.startsWith("0") ? leadingZeroRadix : 10);
                int bits = i < parts.length - 1 ? 8 : 8 * (4 - i);
                if (n >= 1L << bits) return null;
                value = value << bits | n;
            }
            return InetAddress.getByAddress(new byte[]{(byte) (value >> 24), (byte) (value >> 16), (byte) (value >> 8), (byte) value});
        } catch (NumberFormatException | UnknownHostException e) {
            return null;
        }
    }
}
