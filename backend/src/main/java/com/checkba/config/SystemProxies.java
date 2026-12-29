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
import java.util.regex.Pattern;

/**
 * Windows 上让后端的出站请求跟随系统代理（手动设置与 PAC 脚本，运行中改了也跟着变）。
 *
 * <p>JVM 在 Windows 上默认不看系统代理，全部直连（dev-board#1918 在 Windows 上实测）；macOS 会在启动时自己读，不归这里管。
 * 打开 JVM 的开关还不够：走系统设置时 JVM 自带的「本机地址直连」不再生效，发往 127.0.0.1 本机服务的请求也会被送去代理，
 * 例外清单写了 {@code <local>} 也一样，所以再包一层。
 *
 * <p>局域网里的地址（自己配的模型多半在这里）也照改动前直接连：代理通常连不到，原来能用的会断。只看写出来的地址：
 * 私有网段和链路本地的 IP、{@code .local}、不带点的主机名。带点的内部域名看不出在不在局域网，仍跟随系统代理和它的例外名单。
 */
public final class SystemProxies {

    private static final String FOLLOW = "java.net.useSystemProxies";
    private static final Pattern IPV4 = Pattern.compile("((25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(?!$)|$)){4}");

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
                boolean direct = isThisComputer(uri.getHost()) || isLocalNetwork(uri.getHost()) && !proxySetByHand(uri);
                return direct ? List.of(Proxy.NO_PROXY) : system.select(uri);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException e) {
                system.connectFailed(uri, sa, e);
            }
        };
    }

    /** 只看写出来的地址，不做域名解析。 */
    private static boolean isThisComputer(String host) {
        if (host == null) return false;
        return host.equalsIgnoreCase("localhost") || host.matches("127(\\.\\d{1,3}){3}") || host.equals("0.0.0.0")
                || host.equals("[::1]") || host.equals("[0:0:0:0:0:0:0:1]");
    }

    /** 启动参数里点名的代理照用，JVM 自己会先看它、再看系统设置。 */
    private static boolean proxySetByHand(URI uri) {
        return System.getProperty(uri.getScheme() + ".proxyHost") != null || System.getProperty("socksProxyHost") != null;
    }

    private static boolean isLocalNetwork(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        boolean ipv6 = h.startsWith("[");
        if (!ipv6 && !IPV4.matcher(h).matches()) return !h.contains(".") || h.endsWith(".local");
        try {
            // 写成 IP 的不会触发域名解析；网卡名（%en0）与判断无关，本机没有那块网卡时还会报错，去掉
            InetAddress ip = InetAddress.getByName(ipv6 ? h.substring(1, h.length() - 1).replaceFirst("%.*", "") : h);
            return ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                    || ip instanceof Inet6Address && (ip.getAddress()[0] & 0xfe) == 0xfc;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
