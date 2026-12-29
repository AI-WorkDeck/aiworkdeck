// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.security.cert.CertPathBuilderException;

/** 连不上是不是公司网络挡的、是哪一种（dev-board#1918）。这两种不会自己好，要请网管放行；其他故障不乱猜。 */
public enum CompanyNetworkBlock {

    /** 代理要密码，本产品不支持。 */
    PROXY_PASSWORD("proxyPassword"),
    /** 对方证书的签发者本机不认：公司网络拆检 HTTPS 时换上了自己的证书。只用来说明原因，连接照样拒绝。 */
    INSPECTED("inspected");

    /** 前端词条 {@code workbench.mobileReceive.error_<code>} 用的名字。 */
    public final String code;

    CompanyNetworkBlock(String code) {
        this.code = code;
    }

    /** JDK 的 HttpClient 不为 407 抛异常，交回一个 body 为 null 的普通响应。 */
    public static CompanyNetworkBlock of(int status) {
        return status == 407 ? PROXY_PASSWORD : null;
    }

    /** 只认「找不到可信的签发者」：证书过期（多半是本机时间不对）、握手被掐断都不算。 */
    public static CompanyNetworkBlock of(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CertPathBuilderException) return INSPECTED;
        }
        return null;
    }
}
