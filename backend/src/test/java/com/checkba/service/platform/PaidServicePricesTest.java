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
        // Key 的写法「账户/第几次登录」：同一个账户重新登录，账户 id 不变、Key 变
        when(account.payer()).thenAnswer(inv -> {
            String key = account.currentKeyOrNull();
            return key == null ? "" : site.currentSite() + ":" + key.split("/")[0] + "#" + key;
        });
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

        prices().agree(prices().payer(), "pkulaw");
        assertEquals(Set.of("qichacha", "ocr"), prices().toAsk(all, 7L));
        when(site.currentSite()).thenReturn("intl");
        assertEquals(all, prices().toAsk(all, 7L), "换了站点价格不同，另问一次");
        when(account.currentKeyOrNull()).thenReturn(null);
        assertEquals(Set.of(), prices().toAsk(all, 7L));
    }

    @Test
    @DisplayName("Review: consent given for account A must not apply to account B on the same site")
    void reviewAccountSwitchMustNotInheritConsent() {
        PaidServicePrices p = prices();
        p.agree(p.payer(), "pkulaw");
        when(account.currentKeyOrNull()).thenReturn("mock-account-B");
        assertEquals(Set.of("pkulaw"), p.toAsk(Set.of("pkulaw"), 7L));
    }

    @Test
    @DisplayName("换走再换回：B 没同意过要问，换回 A（重新登录，Key 变了）不用再问；早先只按站点记的不算")
    void agreementFollowsTheAccount() {
        PaidServicePrices p = prices();
        Set<String> law = Set.of("pkulaw");
        rows.put("price.agreed.cn.pkulaw", "true");
        assertEquals(law, p.toAsk(law, 7L), "旧记录不知道是哪个账户点的");
        when(account.currentKeyOrNull()).thenReturn("a/1");
        p.agree(p.payer(), "pkulaw");
        when(account.currentKeyOrNull()).thenReturn("b/1");
        assertEquals(law, p.toAsk(law, 7L));
        when(account.currentKeyOrNull()).thenReturn("a/2");
        assertEquals(Set.of(), p.toAsk(law, 7L));
        assertFalse(rows.toString().contains("a/1"), "Key 不写进设置");
    }

    @Test
    @DisplayName("认不出是哪个账户：不记同意、不给价格；查价时把账户 id 补上就给价格")
    void unknownAccountNeverAgrees() {
        String unknown = "cn:?#awdk_test";
        doReturn(unknown).when(account).payer();
        PaidServicePrices p = prices();
        p.agree(unknown, "pkulaw");
        p.agree("", "pkulaw");
        p.agree(null, "pkulaw");
        assertEquals(Map.of(), rows);
        assertEquals(Set.of("pkulaw"), p.toAsk(Set.of("pkulaw"), 7L));
        var quote = p.lookUp();
        assertNull(p.priceText(quote, "pkulaw"));
        assertTrue(quote.charges("pkulaw"), "当作还不知道价格，先不调用");

        doAnswer(inv -> {
            doReturn("cn:a#awdk_test").when(account).payer();
            return Map.of();
        }).when(account).profileIdentity();
        quote = p.lookUp();
        assertEquals("cn:a#awdk_test", quote.payer());
        assertNotNull(p.priceText(quote, "pkulaw"));
    }

    @Test
    @DisplayName("查价期间换了账户：不给价格")
    void noPriceWhenTheAccountChangesMeanwhile() throws Exception {
        doAnswer(inv -> {
            when(account.currentKeyOrNull()).thenReturn("b");
            return new ObjectMapper().readTree(PRICES);
        }).when(gateway).getPricing(anyInt());
        PaidServicePrices p = prices();
        assertNull(p.priceText(p.lookUp(), "pkulaw"));
    }

    @Test
    @DisplayName("按钮花余额：账户还是看价格时那个才执行，执行期间带着它；换了不执行；没带来就一分不许花；没有平台代采的部署照旧")
    void spendIsBoundToTheAccountThatSawThePrice() {
        PaidServicePrices p = prices();
        String seen = p.payer();
        assertEquals(seen, p.spend(seen, PaidCallScope::payer));
        assertNull(PaidCallScope.payer(), "执行完就放下");
        assertEquals("", p.spend(null, PaidCallScope::payer));
        when(account.currentKeyOrNull()).thenReturn("b");
        assertThrows(GatewayException.class, () -> p.spend(seen, () -> fail("must not run")));
        assertNull(prices(false).spend(null, PaidCallScope::payer));
    }

    @Test
    @DisplayName("换线程执行时，付款账户跟着走（含 PlatformAiUserScope.wrap）")
    void thePayerFollowsTheWorkToAnotherThread() throws Exception {
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        PaidCallScope.call("cn:a#1", () -> {
            for (Runnable task : List.<Runnable>of(PaidCallScope.wrap(() -> seen.add(PaidCallScope.payer())),
                    com.checkba.service.ai.PlatformAiUserScope.wrap((Runnable) () -> seen.add(PaidCallScope.payer())))) {
                Thread t = new Thread(task);
                t.start();
                try { t.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return null;
        });
        assertEquals(List.of("cn:a#1", "cn:a#1"), seen);
    }

    @Test
    @DisplayName("精确 op 单价：不回落通配价，国际站亚美分精确值保留小数位而非粗暴四舍五入到整分")
    void exactOpPriceTextMatchesExactOpAndPreservesSubCentPrecision() throws Exception {
        PaidServicePrices p = prices();

        // Only wildcard qichacha/* exists -> exactOpPriceText("qichacha", "search_tenders") MUST return null (never fall back to *)
        PaidServicePrices.Quote wildcardOnly = p.lookUp();
        assertNull(p.exactOpPriceText(wildcardOnly, "qichacha", "search_tenders"));

        // Exact op on cn: 36 cents -> ¥0.36 / 次
        answers("""
                {"pricing":[
                  {"service":"qichacha","op":"*","unit":"call","enabled":true,"creditsPerUnit":12},
                  {"service":"qichacha","op":"search_tenders","unit":"call","enabled":true,"creditsPerUnit":36}
                ]}""");
        PaidServicePrices.Quote cnQuote = p.lookUp();
        assertEquals("¥0.36 / 次", p.exactOpPriceText(cnQuote, "qichacha", "search_tenders"));
        assertEquals("¥0.36 / 次", p.cachedExactOpPriceText("qichacha", "search_tenders"));
        assertNull(p.exactOpPriceText(cnQuote, "qichacha", "get_tender_detail"));

        // Exact op on intl with sub-cent exactCentsPerUnit (5.3683272 cents -> $0.0537 / 次) and whole cent (36 -> $0.36 / 次)
        when(site.currentSite()).thenReturn("intl");
        answers("""
                {"pricing":[
                  {"service":"qichacha","op":"*","unit":"call","enabled":true,"exactCentsPerUnit":1.7894424},
                  {"service":"qichacha","op":"search_tenders","unit":"call","enabled":true,"exactCentsPerUnit":5.3683272},
                  {"service":"qichacha","op":"get_tender_detail","unit":"call","enabled":true,"exactCentsPerUnit":36}
                ]}""");
        PaidServicePrices.Quote intlQuote = p.lookUp();
        assertEquals("$0.0537 / 次", p.exactOpPriceText(intlQuote, "qichacha", "search_tenders"),
                "sub-cent intl price must keep 4-decimal precision instead of rounding to $0.05");
        assertEquals("$0.36 / 次", p.exactOpPriceText(intlQuote, "qichacha", "get_tender_detail"),
                "whole-cent intl price keeps 2-decimal formatting");
    }
}
