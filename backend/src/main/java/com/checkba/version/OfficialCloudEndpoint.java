// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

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
 *   <li>账户连的是国际站（{@code workdeck.ai} 系）时走国际独立案件库：
 *       账户与案卷留在国际站，不回落大陆服务器；国际案件库尚未部署时
 *       （{@link #INTL_CASE_SERVER_LIVE} = false）回 null = 本站没有官方案件库，客户端不去连；</li>
 *   <li>其余（大陆站）走 {@link #CN_OFFICIAL_BASE_URL}。</li>
 * </ul>
 *
 * <p>这条通道上跑的是长期设备令牌，所以一律过 {@link AccountEndpoint#requireSecure}
 * （https，回环 http 例外供本地联调）——与账户 Key 那条通道同一条红线。
 */
public final class OfficialCloudEndpoint {

    /** 大陆站的官方团队案件库（与官网、插件云同一台 ECS 上的独立 case profile 实例）。 */
    public static final String CN_OFFICIAL_BASE_URL = "https://case.aiworkdeck.com";

    public static final String INTL_OFFICIAL_BASE_URL = "https://case.workdeck.ai";

    /**
     * 站点有没有官方案件库的唯一开关（dev-board#1659）。大陆站恒有；国际站的 case.workdeck.ai
     * 尚未部署（公网 DNS 里没有这个主机），为 false 时 {@link #resolve} 对国际站回 null，
     * 客户端按站点判定「没有案件库」，不再每次去连一个不存在的主机。国际案件库上线时把这里改成 true。
     * 显式配置的 {@code cloud.collab.base-url} 不受这个开关影响。
     */
    static final boolean INTL_CASE_SERVER_LIVE = false;

    private OfficialCloudEndpoint() {
    }

    /**
     * @param configuredBaseUrl {@code cloud.collab.base-url}，留空表示按账户站点派生
     * @param accountBaseUrl    {@code ai.account.base-url}（local-mode 下已由 site.json 决定）
     * @return 当前站点的官方案件库地址；null = 本站没有官方案件库（见 {@link #INTL_CASE_SERVER_LIVE}）
     * @throws IllegalArgumentException 显式配置了非 https 且非回环的地址
     */
    public static String resolve(String configuredBaseUrl, String accountBaseUrl) {
        return resolve(configuredBaseUrl, accountBaseUrl, INTL_CASE_SERVER_LIVE);
    }

    /** 单测用：按给定的国际站开关解析（验证开关打开后国际站的地址）。 */
    static String resolve(String configuredBaseUrl, String accountBaseUrl, boolean intlCaseServerLive) {
        if (configuredBaseUrl != null && !configuredBaseUrl.isBlank()) {
            return AccountEndpoint.requireSecure(configuredBaseUrl.trim());
        }
        if (isInternationalSite(accountBaseUrl)) {
            return intlCaseServerLive ? INTL_OFFICIAL_BASE_URL : null;
        }
        return CN_OFFICIAL_BASE_URL;
    }

    /**
     * 按**主机**判定站点，不用 {@code contains("workdeck.ai")}——那会把
     * {@code workdeck.ai.evil.com} 也算成国际站（同 AccountEndpoint 不用
     * {@code startsWith("127.")} 判回环的理由）。
     *
     * <p>公开给别处复用（{@code AwdkLoginService.accountIdentity()} 要按站点告诉插件
     * 登录页该给手机号还是邮箱）：站点判定只该有这一份，再抄一遍就会有一份用
     * {@code contains} 的影子实现。
     */
    public static boolean isInternationalSite(String accountBaseUrl) {
        if (accountBaseUrl == null || accountBaseUrl.isBlank()) return false;
        try {
            String host = URI.create(accountBaseUrl.trim()).getHost();
            if (host == null) return false;
            String normalized = host.toLowerCase(Locale.ROOT);
            return normalized.equals("workdeck.ai") || normalized.endsWith(".workdeck.ai");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * C49 (CEO 2026-11-30): is this library one of AI WorkDeck's own case servers (where large files are billed to
     * the AWD account and need its backup consent)? Decided by the library URL alone (scheme, host, port), against
     * the two official hosts and the configured {@code cloud.collab.base-url} (staging and private deployments point
     * "official" there), whatever kind of connection reached it: a username/password connection to
     * case.aiworkdeck.com is still official, so a "custom library" is never a billing bypass. Hosts are compared
     * exactly (no suffix match: case.aiworkdeck.com.evil.test is custom). An unknown or unparsable URL counts as
     * official, so doubt keeps the consent path.
     */
    public static boolean isOfficialCaseUrl(String url, String configuredBaseUrl) {
        String origin = origin(url);
        if (origin == null) return true;
        // CEO guard (C49): our own case hosts are official whatever the scheme or port, so http:// or another port
        // can't turn them into a "custom" library that skips AWD consent. Exact host match only (no suffix match).
        String host = URI.create(url.trim()).getHost().toLowerCase(Locale.ROOT);
        if (host.equals(URI.create(CN_OFFICIAL_BASE_URL).getHost()) || host.equals(URI.create(INTL_OFFICIAL_BASE_URL).getHost())) return true;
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
