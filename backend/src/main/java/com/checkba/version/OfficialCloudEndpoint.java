// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.brand.BrandConfig;
import com.checkba.service.account.AccountEndpoint;

import java.net.URI;
import java.util.Locale;

/**
 * 官方团队案件库的地址解析。
 *
 * <p>「案件库地址」在 v2 里是用户手输的数据（{@code cloud_connection.server_url}），
 * 官方案件库上线后不该再让律师去背一个域名——本类是「不填地址时用哪个」的唯一出口。
 *
 * <p>三条分支，各有各的理由：
 * <ul>
 *   <li>{@code cloud.collab.base-url} 显式配置优先——自建与私有部署靠它把「官方」
 *       指到自己的服务器上（能力保留是拍板项，不做成写死的域名）；</li>
 *   <li>账户连的是国际站（品牌 intl 站的域名）时走国际独立案件库：
 *       账户与案卷留在国际站，不回落大陆服务器；案件库尚未开放时
 *       （品牌配置 {@code caseLibraryOpen: false}）回 null = 本站没有官方案件库，客户端不去连；</li>
 *   <li>其余（大陆站）走 品牌配置里 cn 站的 {@code hosts.caseLibrary}。</li>
 * </ul>
 *
 * <p>这条通道上跑的是长期设备令牌，所以一律过 {@link AccountEndpoint#requireSecure}
 * （https，回环 http 例外供本地联调）——与账户 Key 那条通道同一条红线。
 */
public final class OfficialCloudEndpoint {

    private OfficialCloudEndpoint() {
    }

    /**
     * @param configuredBaseUrl {@code cloud.collab.base-url}，留空表示按账户站点派生
     * @param accountBaseUrl    {@code ai.account.base-url}（local-mode 下已由 site.json 决定）
     * @return 当前站点的官方案件库地址；null = 本站没有官方案件库，或已登记地址但尚未开放（{@code caseLibraryOpen}）
     * @throws IllegalArgumentException 显式配置了非 https 且非回环的地址
     */
    public static String resolve(String configuredBaseUrl, String accountBaseUrl) {
        if (configuredBaseUrl != null && !configuredBaseUrl.isBlank()) {
            return AccountEndpoint.requireSecure(configuredBaseUrl.trim());
        }
        String site = siteOf(accountBaseUrl);
        return BrandConfig.get().isCaseLibraryOpen(site) ? BrandConfig.get().host(site, "caseLibrary") : null;
    }

    /** 账户地址属于哪个站点，按品牌配置里各站的账户主机与官网域名判定（{@link BrandConfig#siteOf}）；认不出时为默认站点。 */
    public static String siteOf(String accountBaseUrl) {
        return BrandConfig.get().siteOf(accountBaseUrl);
    }

    /** 公开给别处复用（{@code AwdkLoginService.accountIdentity()} 等）：站点判定只该有这一份。 */
    public static boolean isInternationalSite(String accountBaseUrl) {
        return "intl".equals(siteOf(accountBaseUrl));
    }

    /**
     * C49 (CEO 2026-11-30): is this library one of the product's own case servers (where large files are billed to
     * the AWD account and need its backup consent)? Decided by the library URL alone (scheme, host, port), against
     * the two official hosts and the configured {@code cloud.collab.base-url} (staging and private deployments point
     * "official" there), whatever kind of connection reached it: a username/password connection to
     * our own library is still official, so a "custom library" is never a billing bypass. Hosts are compared
     * exactly (no suffix match: case.example.com.evil.test is custom). An unknown or unparsable URL counts as
     * official, so doubt keeps the consent path.
     */
    public static boolean isOfficialCaseUrl(String url, String configuredBaseUrl) {
        String origin = origin(url);
        if (origin == null) return true;
        // CEO guard (C49): our own case hosts are official whatever the scheme or port, so http:// or another port
        // can't turn them into a "custom" library that skips AWD consent. Exact host match only (no suffix match).
        String host = URI.create(url.trim()).getHost().toLowerCase(Locale.ROOT);
        if (BrandConfig.get().caseLibraryHosts().contains(host)) return true;
        String configured = configuredBaseUrl == null || configuredBaseUrl.isBlank() ? null : origin(configuredBaseUrl);
        return origin.equals(configured);
    }

    /** scheme://host:port, lower-cased, default port filled in; null when it isn't an absolute http(s) URL. */
    private static String origin(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme(), host = u.getHost();
            if (scheme == null || host == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !scheme.equals("http")) return null;
            int port = u.getPort() != -1 ? u.getPort() : scheme.equals("https") ? 443 : 80;
            return scheme + "://" + host.toLowerCase(Locale.ROOT) + ":" + port;
        } catch (Exception e) {
            return null;
        }
    }
}
