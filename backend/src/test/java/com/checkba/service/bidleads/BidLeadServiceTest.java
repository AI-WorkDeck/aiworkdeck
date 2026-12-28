// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.account.AccountService;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BidLeadServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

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
        when(prices.cachedExactOpPriceText(ExternalServiceProvider.QICHACHA, "search_tenders")).thenReturn("¥0.36 / 次");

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

        BidLeadSearchResult res = service.search(8L, q);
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

        LeadRecord first = service.detail(8L, "f79ace25");
        assertEquals("完整招标公告正文内容", first.fullText());
        assertEquals("2027-01-15 09:30:00", first.deadline());
        assertEquals("广州市番禺区信访局", first.buyer());

        // Repeat call 5 minutes later -> hits 15-min cache, ZERO second billable gateway call!
        clock.addAndGet(5 * 60 * 1000L);
        LeadRecord second = service.detail(8L, "f79ace25");
        assertEquals(first, second);
        verify(gateway, times(1)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));

        // Different account payer -> isolated cache key, must fetch separately
        when(accountService.payer()).thenReturn("cn:acct-2#gen-2");
        service.detail(8L, "f79ace25");
        verify(gateway, times(2)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));

        // After 16 minutes -> cache expired, fetches fresh
        clock.addAndGet(16 * 60 * 1000L);
        service.detail(8L, "f79ace25");
        verify(gateway, times(3)).call(eq("qichacha"), eq("get_tender_detail"), eq(Map.of("id", "f79ace25")), eq(60));
    }

    @Test
    void mcpErrorPayloadRaisesGatewayUpstreamExceptionInsteadOfMisparse() {
        ObjectNode data = JSON.createObjectNode();
        data.put("raw", "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32000,\"message\":\"upstream busy\"}}");
        when(gateway.call(eq("qichacha"), eq("search_tenders"), anyMap(), eq(60)))
                .thenReturn(new PlatformGatewayClient.Result(data, 0, 0, "call"));

        GatewayException ex = assertThrows(GatewayException.class,
                () -> service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("法律顾问")))));
        assertEquals(GatewayException.Kind.UPSTREAM_FAILED, ex.getKind());
    }
}
