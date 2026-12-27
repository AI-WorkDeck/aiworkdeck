// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.platform;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 首次使用按次收费的服务：先查价，查不到就是不知道，绝不编数字（dev-board#2827）。 */
class PaidServicePricesTest {

    private static final String PRICES = """
            {"pricing":[
              {"service":"pkulaw","op":"*","unit":"call","enabled":true,"creditsPerUnit":60},
              {"service":"qichacha","op":"*","unit":"call","enabled":true,"creditsPerUnit":30},
              {"service":"qichacha","op":"eci_info","unit":"call","enabled":true,"creditsPerUnit":100},
              {"service":"ocr","op":"recognize","unit":"page","enabled":false,"creditsPerUnit":9}]}""";

    private final Map<String, String> rows = new ConcurrentHashMap<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final AccountService account = mock(AccountService.class);
    private final PlatformGatewayClient gateway = mock(PlatformGatewayClient.class);
    private final SiteProfileService site = mock(SiteProfileService.class);
    private long now = 1_800_000_000_000L;

    @BeforeEach
    void setUp() throws Exception {
        when(settings.get(anyString(), any())).thenAnswer(inv -> rows.getOrDefault(inv.<String>getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> rows.put(inv.getArgument(0), inv.getArgument(1))).when(settings).set(anyString(), any());
        when(account.currentKeyOrNull()).thenReturn("awdk_test");
        when(site.currentSite()).thenReturn("cn");
        answers(PRICES);
    }

    private void answers(String json) throws Exception {
        doReturn(new ObjectMapper().readTree(json)).when(gateway).getPricing(anyInt());
    }

    private PaidServicePrices prices() {
        return prices(true);
    }

    private PaidServicePrices prices(boolean desktop) {
        PaidServicePrices p = new PaidServicePrices(new ExternalProviderResolver(settings, desktop), settings, account, gateway, site);
        p.now = () -> now;
        p.wait = Duration.ofMillis(200);
        return p;
    }

    private String line(String service) {
        return prices().priceText(prices().lookUp(), service);
    }

    @Test
    @DisplayName("收费工具对应表：法律四个、企业三个，其他不收费")
    void paidTools() {
        for (String tool : List.of("law_search", "case_search", "law_recognition", "get_law_article")) {
            assertEquals("pkulaw", PaidServicePrices.serviceOfTool(tool));
        }
        for (String tool : List.of("qichacha_query", "qichacha_equity_penetration", "qichacha_ipr")) {
            assertEquals("qichacha", PaidServicePrices.serviceOfTool(tool));
        }
        assertNull(PaidServicePrices.serviceOfTool("read_document"));
    }

    @Test
    @DisplayName("价格写法与界面一致：¥0.6 / 次、¥0.3 起；美元站两位小数")
    void priceTextMatchesTheApp() {
        assertEquals("法规、案例检索  ¥0.6 / 次", line("pkulaw"));
        assertEquals("企业信息  ¥0.3 起 / 次", line("qichacha"));
        when(site.currentSite()).thenReturn("intl");
        assertEquals("法规、案例检索  $0.60 / 次\n\n金额四舍五入到分。", line("pkulaw"));
    }

    @Test
    @DisplayName("取不到时用同一站点 24 小时内取到过的价；更早的、别的站点的都不用")
    void lastPriceOfTheSameSiteForADay() {
        assertEquals("法规、案例检索  ¥0.6 / 次", line("pkulaw"));
        doThrow(new IllegalStateException("down")).when(gateway).getPricing(anyInt());
        now += Duration.ofHours(23).toMillis();
        assertEquals("法规、案例检索  ¥0.6 / 次", line("pkulaw"));
        when(site.currentSite()).thenReturn("intl");
        assertNull(line("pkulaw"), "人民币的数字不能写成美元");
        when(site.currentSite()).thenReturn("cn");
        now += Duration.ofHours(2).toMillis();
        assertNull(line("pkulaw"));
    }

    @Test
    @DisplayName("官网答了但没有这一项：以官网当次的回答为准，不用旧价")
    void aLiveAnswerWithoutTheServiceIsUnknown() throws Exception {
        assertNotNull(line("pkulaw"));
        answers("{\"pricing\":[{\"service\":\"qichacha\",\"op\":\"*\",\"enabled\":true,\"creditsPerUnit\":30}]}");
        assertNull(line("pkulaw"));
        assertNull(line("ocr"), "没有开放的服务没有价格");
    }

    @Test
    @DisplayName("会不会扣钱：官网当次说没开放、或标价 0 的不会；取不到、旧价里没有、金额看不懂的都当会")
    void whatChargesTheBalance() throws Exception {
        assertTrue(prices().lookUp().charges("pkulaw"));
        assertFalse(prices().lookUp().charges("ocr"), "没开放：官网拒绝，不扣费");
        doThrow(new IllegalStateException("down")).when(gateway).getPricing(anyInt());
        assertTrue(prices().lookUp().charges("ocr"), "旧回答不能证明现在没开放");
        answers("{\"pricing\":[{\"service\":\"pkulaw\",\"op\":\"*\",\"enabled\":true,\"creditsPerUnit\":0},"
                + "{\"service\":\"qichacha\",\"op\":\"*\",\"enabled\":true}]}");
        assertFalse(prices().lookUp().charges("pkulaw"));
        assertTrue(prices().lookUp().charges("qichacha"));
        assertNull(line("qichacha"));
        answers("{\"pricing\":[]}");
        assertTrue(prices().lookUp().charges("pkulaw"), "空清单不是「没开放」");
    }

    @Test
    @DisplayName("官网很慢：等到上限就算不知道，不会一直等")
    void slowAnswerIsUnknown() {
        CountDownLatch never = new CountDownLatch(1);
        doAnswer(inv -> { never.await(); return null; }).when(gateway).getPricing(anyInt());
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertNull(line("pkulaw")));
        never.countDown();
    }

    @Test
    @DisplayName("查价途中换了站点：那次回答作废")
    void aSiteSwitchDuringTheLookUpVoidsTheAnswer() {
        doAnswer(inv -> { when(site.currentSite()).thenReturn("intl"); return new ObjectMapper().readTree(PRICES); })
                .when(gateway).getPricing(anyInt());
        assertNull(line("pkulaw"));
        assertTrue(rows.isEmpty(), rows.toString());
    }

    @Test
    @DisplayName("要问的只有从余额扣的：没连账户、团队服务器、自己接的账号、已经点过继续的都不问")
    void whoIsAsked() {
        Set<String> all = Set.of("pkulaw", "qichacha", "ocr");
        assertEquals(all, prices().toAsk(all, 7L));
        assertEquals(Set.of(), prices(false).toAsk(all, 7L));
        var own = mock(com.checkba.service.ai.mcp.UserMcpConnectionService.class);
        when(own.hasOverride("pkulaw")).thenReturn(true);
        PaidServicePrices mine = prices();
        mine.setUserConnections(own);
        assertEquals(Set.of("qichacha", "ocr"), mine.toAsk(all, 7L));

        prices().agree("cn", "pkulaw");
        assertEquals(Set.of("qichacha", "ocr"), prices().toAsk(all, 7L));
        when(site.currentSite()).thenReturn("intl");
        assertEquals(all, prices().toAsk(all, 7L), "换了站点价格不同，另问一次");
        when(account.currentKeyOrNull()).thenReturn(null);
        assertEquals(Set.of(), prices().toAsk(all, 7L));
    }
}
