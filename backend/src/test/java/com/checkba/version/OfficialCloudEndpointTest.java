// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 官方团队案件库地址的派生（dev-board#439 第 1 环）。
 *
 * 三条分支各有各的理由，别合并成一句三目：
 * ① 显式配置优先——自建/私有部署靠它把「官方」指到自己的服务器上（能力保留是拍板项）；
 * ② 国际站（workdeck.ai）：案件库未部署时（INTL_CASE_SERVER_LIVE=false）回 null = 本站没有，
 *    上线后走 case.workdeck.ai，与大陆独立；
 * ③ 其余（大陆站）走 case.aiworkdeck.com。
 */
class OfficialCloudEndpointTest {

    @Test
    void mainlandAccountWithoutConfigurationGetsTheOfficialCaseLibrary() {
        assertEquals("https://case.aiworkdeck.com",
                OfficialCloudEndpoint.resolve("", "https://www.aiworkdeck.com"));
        assertEquals("https://case.aiworkdeck.com",
                OfficialCloudEndpoint.resolve(null, "https://www.aiworkdeck.com"));
    }

    /** 国际案件库尚未部署（dev-board#1659）：按站点判定没有，不派生一个不存在的主机。 */
    @Test
    void internationalSiteHasNoCaseLibraryWhileTheSwitchIsOff() {
        assertFalse(OfficialCloudEndpoint.INTL_CASE_SERVER_LIVE);
        assertNull(OfficialCloudEndpoint.resolve("", "https://www.workdeck.ai"));
        assertNull(OfficialCloudEndpoint.resolve(null, "https://workdeck.ai"));
    }

    @Test
    void internationalAccountGetsItsOwnCaseLibraryOnceTheSwitchIsOn() {
        assertEquals("https://case.workdeck.ai", OfficialCloudEndpoint.resolve("", "https://www.workdeck.ai", true));
        assertEquals("https://case.workdeck.ai", OfficialCloudEndpoint.resolve(null, "https://workdeck.ai", true));
        assertEquals("https://case.aiworkdeck.com", OfficialCloudEndpoint.resolve("", "https://www.aiworkdeck.com", true));
    }

    /** 域名是否「workdeck.ai 系」按主机判定，不能用 contains——那会把 workdeck.ai.evil.com 也算进去。 */
    @Test
    void lookalikeHostIsNotTreatedAsTheInternationalSite() {
        assertEquals("https://case.aiworkdeck.com",
                OfficialCloudEndpoint.resolve("", "https://workdeck.ai.evil.com"));
    }

    @Test
    void explicitConfigurationIsUsedAsIsOnBothSites() {
        assertEquals("https://case.example.com",
                OfficialCloudEndpoint.resolve("https://case.example.com", "https://www.aiworkdeck.com"));
        assertEquals("https://case.example.com",
                OfficialCloudEndpoint.resolve("https://case.example.com/", "https://www.workdeck.ai"));
    }

    /** 设备令牌走这条通道，明文 http 一律拒绝（回环例外，供本地联调）——口径同 AccountEndpoint。 */
    @Test
    void plainHttpConfigurationIsRejectedButLoopbackIsAllowed() {
        assertThrows(IllegalArgumentException.class,
                () -> OfficialCloudEndpoint.resolve("http://case.example.com", "https://www.aiworkdeck.com"));
        assertEquals("http://localhost:9696",
                OfficialCloudEndpoint.resolve("http://localhost:9696", "https://www.aiworkdeck.com"));
    }

    /**
     * C49 (CEO 11-30): only AI WorkDeck's own case servers carry AWD billing, so only they need the account's backup
     * consent. "Official" is decided by the library URL (scheme, host, port) against the official hosts and the
     * configured cloud.collab.base-url, whatever kind of connection reached it: a username/password connection to
     * case.aiworkdeck.com is still official, so "custom library" is never a billing bypass.
     */
    @org.junit.jupiter.api.Test
    void officialCaseUrlMatchesTheOfficialHostsAndTheConfiguredOneOnly() {
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.aiworkdeck.com/git/5.git", null));
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("HTTPS://Case.AIWorkDeck.com:443/", ""));
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.workdeck.ai/git/9.git", null));
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://localhost:18045/git/3.git", "https://localhost:18045/"),
                "the configured official (staging) counts");
        org.junit.jupiter.api.Assertions.assertFalse(OfficialCloudEndpoint.isOfficialCaseUrl("https://localhost:18046/git/3.git", "https://localhost:18045"),
                "another port is another server");
        org.junit.jupiter.api.Assertions.assertFalse(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.aiworkdeck.com.evil.test/git/5.git", null),
                "a look-alike host is custom");
        // CEO guard (no billing bypass): our hosts are official whatever the scheme or port
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("http://case.aiworkdeck.com/git/5.git", null),
                "plain http to our host is still official");
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("https://case.workdeck.ai:8443/git/5.git", null),
                "another port on our host is still official");
        org.junit.jupiter.api.Assertions.assertFalse(OfficialCloudEndpoint.isOfficialCaseUrl("http://127.0.0.1:19880/git/1.git", null), "a firm's own server");
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl(null, null), "unknown URL: treated as official (keeps consent)");
        org.junit.jupiter.api.Assertions.assertTrue(OfficialCloudEndpoint.isOfficialCaseUrl("not a url", null), "unparsable: treated as official");
    }
}
