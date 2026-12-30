// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.account.AccountService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PaidCallScope;
import com.checkba.service.platform.PaidServicePrices;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BidLeadServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRICE = "¥0.36 / 次";

    private ExternalProviderResolver resolver;
    private PlatformGatewayClient gateway;
    private AccountService accountService;
    private PaidServicePrices prices;
    private SiteProfileService sites;
    private PlatformGatewayBidLeadAdapter adapter;
    private BidLeadService service;
    private AtomicLong clock;

    @BeforeEach
    void setup() {
        resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.QICHACHA)).thenReturn(ExternalServiceProvider.PLATFORM);

        gateway = mock(PlatformGatewayClient.class);
        when(gateway.connected()).thenReturn(true);

        accountService = mock(AccountService.class);
        when(accountService.payer()).thenReturn("cn:acct-1#gen-1");

        prices = mock(PaidServicePrices.class);
        when(prices.cachedExactOpPriceText(ExternalServiceProvider.QICHACHA, "search_tenders")).thenReturn(PRICE);
        when(prices.cachedExactOpPriceText(ExternalServiceProvider.QICHACHA, "get_tender_detail")).thenReturn(PRICE);

        sites = mock(SiteProfileService.class);
        when(sites.currentSite()).thenReturn("cn");

        clock = new AtomicLong(1_700_000_000_000L);
        adapter = new PlatformGatewayBidLeadAdapter(true, resolver, gateway, accountService, prices, sites);
        adapter.clock = clock::get;
        service = new BidLeadService(adapter);
    }

    private static PlatformGatewayClient.Result sseResult(String innerJsonText) throws Exception {
        ObjectNode textContent = JSON.createObjectNode();
        textContent.put("type", "text");
        textContent.put("text", innerJsonText);
        ObjectNode resultObj = JSON.createObjectNode();
        resultObj.set("content", JSON.createArrayNode().add(textContent));
        ObjectNode rpc = JSON.createObjectNode();
        rpc.put("jsonrpc", "2.0");
        rpc.put("id", "1");
        rpc.set("result", resultObj);
        String sse = "event: message\ndata: " + JSON.writeValueAsString(rpc) + "\n\n";
        ObjectNode data = JSON.createObjectNode();
        data.put("raw", sse);
        return new PlatformGatewayClient.Result(data, 36, 1.0, "call");
    }

    @Test
    void statusReflectsPlatformGatewayReadinessDynamicPriceHintAndZeroMcpJargon() {
        BidLeadStatus ready = service.status(8L);
        assertTrue(ready.available());
        assertEquals("platform-gateway", ready.mode());
        assertEquals("platform-gateway:qichacha", ready.provider());
        assertTrue(ready.signedIn());
        assertEquals("¥0.36 / 次", ready.priceHint());
        assertFalse(ready.message().toLowerCase().contains("mcp"));
        assertFalse(ready.connectionRevision().isBlank());

        // Switching signed-in account changes connectionRevision so frontend caches invalidate cleanly
        when(accountService.payer()).thenReturn("cn:acct-2#gen-2");
        BidLeadStatus switched = service.status(8L);
        assertNotEquals(ready.connectionRevision(), switched.connectionRevision());

        // Signed out -> not_signed_in with human copy (zero MCP/Token/Gateway words)
        when(gateway.connected()).thenReturn(false);
        BidLeadStatus signedOut = service.status(8L);
        assertFalse(signedOut.available());
        assertEquals("not_signed_in", signedOut.mode());
        assertFalse(signedOut.signedIn());
        assertFalse(signedOut.message().toLowerCase().contains("mcp"));
        assertFalse(signedOut.message().toLowerCase().contains("token"));

        // Disabled -> unavailable
        PlatformGatewayBidLeadAdapter disabledAdapter = new PlatformGatewayBidLeadAdapter(false, resolver, gateway, accountService, prices, sites);
        BidLeadService disabledSvc = new BidLeadService(disabledAdapter);
        BidLeadStatus disabled = disabledSvc.status(8L);
        assertFalse(disabled.available());
        assertEquals("unavailable", disabled.mode());
        assertEquals("", disabled.priceHint());
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchCallsOfficialGatewayWithStrict14FieldWhitelistAndNormalizesLiveSsePayload() throws Exception {
        String searchJson = """
                {
                  "查询摘要": { "命中总数": 15314, "结果说明": "共检索到 15314 条标讯，已返回前 20 条" },
                  "标讯列表": [{
                    "标讯ID": "f79ace25",
                    "标题": "广州市番禺区信访局法律咨询招标",
                    "信息类型": "招标公告",
                    "公告子状态": "招标",
                    "省市区": "广东省-广州市-番禺区",
                    "招采单位": [{"企业ID": "eid1.xyz", "企业名称": "广州市番禺区信访局"}],
                    "标讯行业分类": ["服务采购"],
                    "预算金额（元）": "120000",
                    "发布时间": "2026-12-28 19:41:55"
                  }]
                }
                """;
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60))).thenReturn(sseResult(searchJson));

        BidLeadSearchQuery q = BidLeadService.queryFromMap(Map.ofEntries(
                Map.entry("keywords", List.of("法律顾问")),
                Map.entry("regions", List.of("广东省-广州市-番禺区")),
                Map.entry("bidStatuses", List.of("招标", "招标变更", "非法状态")),
                Map.entry("industries", List.of("法律服务", "服务采购")),
                Map.entry("budgetMin", 100000),
                Map.entry("smartSort", true),
                Map.entry("cursor", "must-be-ignored"),
                Map.entry("limit", 50),
                Map.entry("userRequest", "must-not-be-sent")
        ));

        BidLeadSearchResult res = service.search(8L, q, PRICE);
        assertEquals(15314, res.total());
        assertNull(res.nextCursor());
        assertEquals(1, res.leads().size());
        assertEquals("f79ace25", res.leads().get(0).leadId());
        assertEquals("platform-gateway:qichacha", res.provider());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(gateway).call(eq("qichacha"), eq("search_tenders"), captor.capture(), eq(60));
        Map<String, Object> sent = captor.getValue();
        assertEquals(List.of("法律顾问"), sent.get("keywords"));
        assertEquals(List.of("广东省广州市番禺区"), sent.get("regions"), "hyphens must be stripped from regions");
        assertEquals(List.of("招标", "招标变更"), sent.get("bidStatuses"));
        assertEquals(List.of("服务采购"), sent.get("TenderIndustries"), "invalid '法律服务' must be filtered out");
        assertEquals(Boolean.TRUE, sent.get("smartSort"));
        assertFalse(sent.containsKey("cursor"));
        assertFalse(sent.containsKey("limit"));
        assertFalse(sent.containsKey("userRequest"));
    }

    @Test
    void detailCaches15MinutesPerAccountAndLeadIdToPreventDoubleBillingAndUnpacksSixSectionJson() throws Exception {
        String detailJson = """
                {
                  "基本信息": {
                    "标讯ID": "f79ace25",
                    "标题": "法律咨询服务招标",
                    "信息类型": "招标公告",
                    "公告子状态": "招标",
                    "行业分类": ["服务采购"],
                    "省市区": "广东省-广州市-番禺区",
                    "发布时间": "2026-12-28 19:41:55"
                  },
                  "金额信息": { "预算金额（元）": "120000" },
                  "时间节点": { "投标截止时间": "2027-01-15 09:30:00" },
                  "参与单位": { "招采单位": [{"企业ID": "eid1.abc", "企业名称": "广州市番禺区信访局"}] },
                  "联系人": [],
                  "正文": { "正文内容": "完整招标公告正文内容", "正文类型": "text" }
                }
                """;
        when(gateway.call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60)))
                .thenReturn(sseResult(detailJson));

        LeadRecord first = service.detail(8L, "f79ace25", PRICE);
        assertEquals("完整招标公告正文内容", first.fullText());
        assertEquals("2027-01-15 09:30:00", first.deadline());
        assertEquals("广州市番禺区信访局", first.buyer());

        // Repeat call 5 minutes later -> hits 15-min cache, ZERO second billable gateway call!
        clock.addAndGet(5 * 60 * 1000L);
        LeadRecord second = service.detail(8L, "f79ace25", PRICE);
        assertEquals(first, second);
        verify(gateway, times(1)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));

        // Different account payer -> isolated cache key, must fetch separately
        when(accountService.payer()).thenReturn("cn:acct-2#gen-2");
        service.detail(8L, "f79ace25", PRICE);
        verify(gateway, times(2)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));

        // After 16 minutes -> cache expired, fetches fresh
        clock.addAndGet(16 * 60 * 1000L);
        service.detail(8L, "f79ace25", PRICE);
        verify(gateway, times(3)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));
    }

    @Test
    void mcpErrorPayloadRaisesGatewayUpstreamExceptionInsteadOfMisparse() {
        ObjectNode data = JSON.createObjectNode();
        data.put("raw", "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32000,\"message\":\"upstream busy\"}}");
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60)))
                .thenReturn(new PlatformGatewayClient.Result(data, 0, 0, "call"));

        GatewayException ex = assertThrows(GatewayException.class,
                () -> service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("法律顾问"))), PRICE));
        assertEquals(GatewayException.Kind.UPSTREAM_FAILED, ex.getKind());
    }

    @Test
    void concurrentDetailCallsShareSingleGatewayInvocationWithoutBlockingOtherKeysAndRecoverAfterFailure() throws Exception {
        String detailA = """
                {
                  "基本信息": { "标讯ID": "lead-A", "标题": "A标讯", "发布时间": "2026-12-28" },
                  "正文": { "正文内容": "A正文", "正文类型": "text" }
                }
                """;
        String detailB = """
                {
                  "基本信息": { "标讯ID": "lead-B", "标题": "B标讯", "发布时间": "2026-12-28" },
                  "正文": { "正文内容": "B正文", "正文类型": "text" }
                }
                """;

        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();

        when(gateway.call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "lead-A")), eq(60)))
                .thenAnswer(inv -> {
                    callsA.incrementAndGet();
                    enteredA.countDown();
                    assertTrue(releaseA.await(5, TimeUnit.SECONDS), "lead-A latch timed out");
                    return sseResult(detailA);
                });
        when(gateway.call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "lead-B")), eq(60)))
                .thenAnswer(inv -> {
                    callsB.incrementAndGet();
                    return sseResult(detailB);
                });

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<LeadRecord> f1 = pool.submit(() -> service.detail(8L, "lead-A", PRICE));
            assertTrue(enteredA.await(5, TimeUnit.SECONDS), "first lead-A call must enter gateway");

            // Second concurrent call for the SAME key joins the in-flight request
            Future<LeadRecord> f2 = pool.submit(() -> service.detail(8L, "lead-A", PRICE));

            // Different key lead-B MUST complete immediately without waiting for lead-A
            Future<LeadRecord> fB = pool.submit(() -> service.detail(8L, "lead-B", PRICE));
            LeadRecord recB = fB.get(2, TimeUnit.SECONDS);
            assertEquals("lead-B", recB.leadId());
            assertEquals("B正文", recB.fullText());
            assertEquals(1, callsB.get());

            // Give f2 a moment to park on the in-flight future, then release lead-A
            Thread.sleep(50);
            releaseA.countDown();

            LeadRecord r1 = f1.get(5, TimeUnit.SECONDS);
            LeadRecord r2 = f2.get(5, TimeUnit.SECONDS);
            assertEquals("lead-A", r1.leadId());
            assertEquals("A正文", r1.fullText());
            assertEquals(r1, r2);
            assertEquals(1, callsA.get(), "concurrent identical detail calls must invoke gateway only once");
        } finally {
            pool.shutdownNow();
        }

        // Failure on a new key must clean up in-flight state, NOT cache, and allow retry to recover
        String detailC = """
                {
                  "基本信息": { "标讯ID": "lead-C", "标题": "C标讯", "发布时间": "2026-12-28" },
                  "正文": { "正文内容": "C正文恢复成功", "正文类型": "text" }
                }
                """;
        AtomicInteger callsC = new AtomicInteger();
        when(gateway.call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "lead-C")), eq(60)))
                .thenAnswer(inv -> {
                    if (callsC.incrementAndGet() == 1) {
                        throw new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, "transient outage");
                    }
                    return sseResult(detailC);
                });

        GatewayException fail = assertThrows(GatewayException.class, () -> service.detail(8L, "lead-C", PRICE));
        assertEquals(GatewayException.Kind.UPSTREAM_FAILED, fail.getKind());
        LeadRecord recovered = service.detail(8L, "lead-C", PRICE);
        assertEquals("C正文恢复成功", recovered.fullText());
        assertEquals(2, callsC.get());
    }

    @Test
    void structuredMcpIsErrorMissingContentAndTruncatedJsonFailSafelyWithoutCachingAndRecoverOnRetry() throws Exception {
        String okDetail = """
                {
                  "基本信息": { "标讯ID": "lead-err", "标题": "恢复后正常标讯", "发布时间": "2026-12-28" },
                  "正文": { "正文内容": "正常正文", "正文类型": "text" }
                }
                """;

        // 1. Ordinary isError=true ("provider busy")
        String isErrorPlain = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"provider busy\"}]}}\n\n";
        // 2. isError=true whose text starts with "Error: " (previously bypassed McpResponseParser prefix check!)
        String isErrorPrefixed = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"Error: provider busy\"}]}}\n\n";
        // 3. Failure envelope with no content
        String isErrorNoContent = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"isError\":true}}";
        String emptyResultNoContent = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{}}";
        // 4. Truncated / malformed JSON (must raise GatewayException UPSTREAM_FAILED, not hutool JSONException)
        String truncatedSse = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"truncated";
        String truncatedRaw = "{\"标讯列表\":[{\"标讯ID\":\"cut";

        List<String> badEnvelopes = List.of(
                isErrorPlain, isErrorPrefixed, isErrorNoContent, emptyResultNoContent, truncatedSse, truncatedRaw
        );

        for (int i = 0; i < badEnvelopes.size(); i++) {
            String leadId = "lead-err-" + i;
            ObjectNode badData = JSON.createObjectNode();
            badData.put("raw", badEnvelopes.get(i));
            when(gateway.call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", leadId)), eq(60)))
                    .thenReturn(new PlatformGatewayClient.Result(badData, 0, 0, "call"))
                    .thenReturn(sseResult(okDetail));

            // First call MUST throw structured GatewayException(UPSTREAM_FAILED) and MUST NOT cache
            GatewayException ex = assertThrows(GatewayException.class, () -> service.detail(8L, leadId, PRICE),
                    "case #" + i + " must throw GatewayException(UPSTREAM_FAILED)");
            assertEquals(GatewayException.Kind.UPSTREAM_FAILED, ex.getKind(), "case #" + i);

            // Second call MUST hit gateway again (proving failure was NOT cached) and recover cleanly
            LeadRecord recovered = service.detail(8L, leadId, PRICE);
            assertEquals("正常正文", recovered.fullText(), "case #" + i + " retry must recover");
            verify(gateway, times(2)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", leadId)), eq(60));
        }

        // Also verify search never normalizes an isError="Error: ..." payload into a synthetic lead
        ObjectNode badSearchData = JSON.createObjectNode();
        badSearchData.put("raw", isErrorPrefixed);
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60)))
                .thenReturn(new PlatformGatewayClient.Result(badSearchData, 0, 0, "call"));
        GatewayException searchEx = assertThrows(GatewayException.class,
                () -> service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("法律顾问"))), PRICE));
        assertEquals(GatewayException.Kind.UPSTREAM_FAILED, searchEx.getKind());
    }

    @Test
    @SuppressWarnings("unchecked")
    void regionNormalizationStripsAllFourHyphenVariantsMatchingFrontend() throws Exception {
        assertEquals("广东省广州市番禺区", PlatformGatewayBidLeadAdapter.normalizeRegionForQuery("广东省-广州市-番禺区"));
        assertEquals("广东省广州市番禺区", PlatformGatewayBidLeadAdapter.normalizeRegionForQuery("广东省\u2013广州市\u2013番禺区"));
        assertEquals("广东省广州市番禺区", PlatformGatewayBidLeadAdapter.normalizeRegionForQuery("广东省\u2014广州市\u2014番禺区"));
        assertEquals("广东省广州市番禺区", PlatformGatewayBidLeadAdapter.normalizeRegionForQuery("广东省\uFF0D广州市\uFF0D番禺区"));

        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60)))
                .thenReturn(sseResult("{\"查询摘要\":{\"命中总数\":0},\"标讯列表\":[]}"));

        BidLeadSearchQuery q = BidLeadService.queryFromMap(Map.of(
                "keywords", List.of("法律顾问"),
                "regions", List.of("广东省-广州市", "江苏省\u2013苏州市", "浙江省\u2014杭州市", "四川省\uFF0D成都市")
        ));
        service.search(8L, q, PRICE);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(gateway).call(eq("qichacha"), eq("search_tenders"), captor.capture(), eq(60));
        assertEquals(List.of("广东省广州市", "江苏省苏州市", "浙江省杭州市", "四川省成都市"), captor.getValue().get("regions"));
    }

    // ---- 扣费前必须已经看到价格 ----

    private static final BidLeadSearchQuery QUERY = BidLeadService.queryFromMap(Map.of("keywords", List.of("法律顾问")));

    private void noCachedPrice() {
        when(prices.cachedExactOpPriceText(anyString(), anyString())).thenReturn(null);
    }

    @Test
    void statusFetchesThePriceWhenNoneIsStoredAndReportsBothPrices() {
        noCachedPrice();
        PaidServicePrices.Quote quote = new PaidServicePrices.Quote("cn", List.of(), true, "cn:acct-1#gen-1");
        when(prices.lookUp()).thenReturn(quote);
        when(prices.exactOpPriceText(quote, "qichacha", "search_tenders")).thenReturn("¥0.36 / 次");
        when(prices.exactOpPriceText(quote, "qichacha", "get_tender_detail")).thenReturn("¥0.40 / 次");

        BidLeadStatus status = service.status(8L);

        assertEquals("¥0.36 / 次", status.priceHint());
        assertEquals("¥0.40 / 次", status.detailPriceHint());
        verify(prices, times(1)).lookUp();
    }

    @Test
    void unknownPriceMeansNoPaidCallForSearchOrDetail() {
        noCachedPrice();
        when(prices.lookUp()).thenReturn(new PaidServicePrices.Quote("cn", List.of(), false, "cn:acct-1#gen-1"));

        assertEquals("", service.status(8L).priceHint());
        assertEquals("price_unavailable", assertThrows(PluginMcpException.class, () -> service.search(8L, QUERY, PRICE)).code());
        assertEquals("price_unavailable", assertThrows(PluginMcpException.class, () -> service.detail(8L, "L1", PRICE)).code());
        verify(gateway, never()).call(anyString(), anyString(), anyMap(), anyInt());
    }

    @Test
    void callerThatShowedNoPriceOrAnOldPriceIsNotCharged() {
        for (String shown : new String[]{null, "", "¥0.10 / 次"}) {
            assertEquals("price_not_shown", assertThrows(PluginMcpException.class, () -> service.search(8L, QUERY, shown)).code());
            assertEquals("price_not_shown", assertThrows(PluginMcpException.class, () -> service.detail(8L, "L1", shown)).code());
        }
        verify(gateway, never()).call(anyString(), anyString(), anyMap(), anyInt());
    }

    @Test
    void detailAlreadyPaidForIsReturnedFreeEvenWhenThePriceIsUnknown() throws Exception {
        when(gateway.call(eq("qichacha"), eq("get_tender_detail"), anyMap(), eq(60))).thenReturn(sseResult(
                "{\"基本信息\":{\"标讯ID\":\"L1\",\"标题\":\"T\"},\"正文\":{\"正文内容\":\"正文\"}}"));
        service.detail(8L, "L1", PRICE);
        noCachedPrice();

        assertEquals("正文", service.detail(8L, "L1", null).fullText());
        verify(gateway, times(1)).call(eq("qichacha"), eq("get_tender_detail"), anyMap(), eq(60));
    }

    // ---- PR #2926 复核后补的几条 ----

    private void livePrice(String price) {
        PaidServicePrices.Quote quote = new PaidServicePrices.Quote("cn", List.of(), true, "cn:acct-1#gen-1");
        when(prices.lookUp()).thenReturn(quote);
        when(prices.exactOpPriceText(eq(quote), eq("qichacha"), anyString())).thenReturn(price);
    }

    @Test
    void aPriceChangedOnTheWebsiteIsUsedEvenWhileTheStoredOneIsFresh() throws Exception {
        livePrice("¥0.50 / 次");
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60))).thenReturn(sseResult("{\"标讯列表\":[]}"));

        assertEquals("¥0.50 / 次", service.status(8L).priceHint());
        assertEquals("price_not_shown", assertThrows(PluginMcpException.class, () -> service.search(8L, QUERY, PRICE)).code());
        assertEquals("price_not_shown", assertThrows(PluginMcpException.class, () -> service.detail(8L, "L1", PRICE)).code());
        verify(gateway, never()).call(anyString(), anyString(), anyMap(), anyInt());

        service.search(8L, QUERY, "¥0.50 / 次");
        verify(gateway, times(1)).call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60));
    }

    @Test
    void theAccountThatSawThePriceIsTheOneThatPays() throws Exception {
        java.util.List<String> paidBy = new java.util.ArrayList<>();
        when(gateway.call(eq("qichacha"), anyString(), anyMap(), eq(60))).thenAnswer(inv -> {
            paidBy.add(PaidCallScope.payer());
            return sseResult("{\"标讯列表\":[]}");
        });
        String seen = service.payerSeen(8L, service.status(8L).connectionRevision());
        PaidCallScope.call(seen, () -> service.search(8L, QUERY, PRICE));
        assertEquals(List.of("cn:acct-1#gen-1"), paidBy);

        // 看价之后换了账户：旧界面带来的那次查询和详情都不发出去。
        String before = service.status(8L).connectionRevision();
        when(accountService.payer()).thenReturn("cn:acct-2#gen-2");
        for (String revision : new String[]{before, null, "", "guess"}) {
            String payer = service.payerSeen(8L, revision);
            assertEquals("price_not_shown", assertThrows(PluginMcpException.class,
                    () -> PaidCallScope.call(payer, () -> service.search(8L, QUERY, PRICE))).code());
            assertEquals("price_not_shown", assertThrows(PluginMcpException.class,
                    () -> PaidCallScope.call(payer, () -> service.detail(8L, "L1", PRICE))).code());
        }
        assertEquals(1, paidBy.size());
    }

    /** 核对过账户之后、发出之前才换账户：不论换在哪一步，都不许由后换上的账户付款。 */
    @Test
    void switchingAccountsHalfwayNeverChargesTheOtherAccount() throws Exception {
        java.util.List<String> paidBy = new java.util.ArrayList<>();
        when(gateway.call(eq("qichacha"), anyString(), anyMap(), eq(60))).thenAnswer(inv -> {
            paidBy.add(String.valueOf(PaidCallScope.payer()));
            return sseResult("{\"标讯列表\":[]}");
        });
        for (int step = 1; step <= 8; step++) {
            int sameUntil = step;
            for (boolean search : new boolean[]{true, false}) {
                AtomicInteger asked = new AtomicInteger();
                when(accountService.payer()).thenAnswer(inv ->
                        asked.incrementAndGet() <= sameUntil ? "cn:acct-1#gen-1" : "cn:acct-2#gen-2");
                try {
                    PaidCallScope.call("cn:acct-1#gen-1", () -> search
                            ? service.search(8L, QUERY, PRICE) : service.detail(8L, "L" + sameUntil, PRICE));
                } catch (PluginMcpException refused) {
                    assertEquals("price_not_shown", refused.code());
                } catch (RuntimeException emptyAnswer) {
                    // 空回复读不出详情，不是这里要看的
                }
            }
        }
        assertTrue(paidBy.stream().allMatch("cn:acct-1#gen-1"::equals), paidBy.toString());
        assertFalse(paidBy.isEmpty());
    }

    @Test
    void identicalSearchesAtTheSameMomentAreChargedOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60))).thenAnswer(inv -> {
            calls.incrementAndGet();
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return sseResult("{\"标讯列表\":[{\"标讯ID\":\"A\",\"标题\":\"T\"}]}");
        });
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<BidLeadSearchResult> one = pool.submit(() -> service.search(8L, QUERY, PRICE));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<BidLeadSearchResult> two = pool.submit(() -> service.search(8L, QUERY, PRICE));
            Thread.sleep(100);
            assertEquals(1, calls.get());
            // 条件不同就是另一次查询。
            Future<BidLeadSearchResult> other = pool.submit(() ->
                    service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("争议解决"))), PRICE));
            Thread.sleep(100);
            release.countDown();
            assertEquals(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS));
            other.get(5, TimeUnit.SECONDS);
            assertEquals(2, calls.get());
        } finally {
            pool.shutdownNow();
        }
        // 做完以后再搜是新的一次。
        service.search(8L, QUERY, PRICE);
        assertEquals(3, calls.get());
    }
}
