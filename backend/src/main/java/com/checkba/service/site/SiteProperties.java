// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 站点配置（前缀 {@code ai.account}）。
 *
 * <p>{@code base-url} 是既有键，保留原语义并继续被 LicenseService / AccountService /
 * AwdkLoginService 的 {@code @Value} 直接读取；本类绑定它只是为了让
 * {@link SiteProfileService} 判断「是否被显式钉住」。
 */
@Component
@ConfigurationProperties(prefix = "ai.account")
public class SiteProperties {

    /** 账户服务基址。非空且与解析出的站点不一致 = 被显式钉住（本地联调 / 团队服务器）。 */
    private String baseUrl = "";

    /** {@code site.json} 缺失时的站点。 */
    private String defaultSite = "cn";

    /** 站点表。key 是站点 id。 */
    private Map<String, Site> sites = new LinkedHashMap<>();

    public static class Site {
        /** 关闭的站点不出现在选择器里，也不能被选中。 */
        private boolean enabled = true;
        private String displayName = "";
        private String baseUrl = "";
        private String registryBaseUrl = "";
        private String telemetryIngestUrl = "";
        /** 组件包下载源，按顺序。packs-base-url 若另有设置，替换第一个。 */
        private String packsBaseUrl = "";
        private String packsBaseUrls = "";
        private String accountPageUrl = "";
        /** 本站的反馈收件箱（POST multipart）。留空 = 这个站点不上传反馈（dev-board#1905）。 */
        private String feedbackIngestUrl = "";
        /**
         * 平台 AI 通道是否要先取得跨境传输的单独同意（个保法第三十九条）。大陆站要；
         * 服务境外用户、境外主体运营的站点可关掉，关掉后登录弹层、设置页都不再征求，运行时闸也放行。
         */
        private boolean crossBorderConsent = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getDisplayName() { return displayName; }
        public void setDisplayName(String displayName) { this.displayName = displayName; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getRegistryBaseUrl() { return registryBaseUrl; }
        public void setRegistryBaseUrl(String registryBaseUrl) { this.registryBaseUrl = registryBaseUrl; }
        public String getTelemetryIngestUrl() { return telemetryIngestUrl; }
        public void setTelemetryIngestUrl(String telemetryIngestUrl) { this.telemetryIngestUrl = telemetryIngestUrl; }
        public void setPacksBaseUrl(String packsBaseUrl) { this.packsBaseUrl = packsBaseUrl; }
        public void setPacksBaseUrls(String packsBaseUrls) { this.packsBaseUrls = packsBaseUrls; }
        public List<String> packSources() { return SiteProperties.packSources(packsBaseUrl, packsBaseUrls); }
        public String getAccountPageUrl() { return accountPageUrl; }
        public void setAccountPageUrl(String accountPageUrl) { this.accountPageUrl = accountPageUrl; }
        public String getFeedbackIngestUrl() { return feedbackIngestUrl; }
        public void setFeedbackIngestUrl(String feedbackIngestUrl) { this.feedbackIngestUrl = feedbackIngestUrl; }
        public boolean isCrossBorderConsent() { return crossBorderConsent; }
        public void setCrossBorderConsent(boolean crossBorderConsent) { this.crossBorderConsent = crossBorderConsent; }
    }

    /** first 为空时就是 all（逗号分隔）；否则用它替换 all 的第一个。 */
    static List<String> packSources(String first, String all) {
        List<String> out = new ArrayList<>();
        for (String url : (all == null ? "" : all).split(",")) if (!url.isBlank()) out.add(trimSlash(url.trim()));
        if (first != null && !first.isBlank()) {
            String url = trimSlash(first.trim());
            if (out.isEmpty()) out.add(url);
            else out.set(0, url);
        }
        return out;
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getDefaultSite() { return defaultSite; }
    public void setDefaultSite(String defaultSite) { this.defaultSite = defaultSite; }
    public Map<String, Site> getSites() { return sites; }
    public void setSites(Map<String, Site> sites) { this.sites = sites; }
}
