// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.ai.mcp.PluginMcpHttpClient;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.plugin.PluginCredentialStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BidLeadServiceTest {

    @TempDir Path dir;
    private final Map<String, String> store = new HashMap<>();
    private PluginMcpHttpClient http;
    private UserMcpConnectionService userMcp;
    private ByoMcpBidLeadAdapter byoAdapter;
    private PlatformGatewayBidLeadAdapter platformDisabled;
    private BidLeadService service;

    private static final String SECRET_TOKEN = "qcc-synthetic-secret-token-never-leak";

    private static final Map<String, Object> SEARCH_TOOL_DEF = Map.of(
            "name", "search_tenders",
            "description", "Search QCC tender announcements",
            "inputSchema", Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "keywords", Map.of("type", "array", "items", Map.of("type", "string")),
                            "regions", Map.of("type", "array", "items", Map.of("type", "string")),
                            "beginDate", Map.of("type", "string"),
                            "TenderIndustries", Map.of("type", "array", "items", Map.of("type", "string")),
                            "budgetMin", Map.of("type", "number")
                    ),
                    "additionalProperties", false
            )
    );

    private static final Map<String, Object> DETAIL_TOOL_DEF = Map.of(
            "name", "get_tender_detail",
            "description", "Get tender detail by id",
            "inputSchema", Map.of(
                    "type", "object",
                    "properties", Map.of("id", Map.of("type", "string")),
                    "required", List.of("id"),
                    "additionalProperties", false
            )
    );

    @BeforeEach
    void setup() {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), nullable(String.class))).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { store.put(i.getArgument(0), i.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        AccountService account = mock(AccountService.class);
        when(account.accountFingerprintOrNull()).thenReturn("acct-1");
        ProjectMemberService members = mock(ProjectMemberService.class);
        http = mock(PluginMcpHttpClient.class);
        when(http.listTools(anyString(), anyString(), any())).thenReturn(List.of(SEARCH_TOOL_DEF, DETAIL_TOOL_DEF));

        userMcp = new UserMcpConnectionService(settings, new PluginCredentialStore(settings, dir.resolve("cred.key").toString()), account, members, http);
        byoAdapter = new ByoMcpBidLeadAdapter(userMcp);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.QICHACHA)).thenReturn(ExternalServiceProvider.PLATFORM);
        platformDisabled = new PlatformGatewayBidLeadAdapter(false, resolver);
        service = new BidLeadService(byoAdapter, platformDisabled);
    }

    private void enableQccTenderFor(Long userId) {
        userMcp.save(userId, ByoMcpBidLeadAdapter.PRESET_ID, new UserMcpConnectionService.Update(null, null, null, SECRET_TOKEN));
        userMcp.test(userId, ByoMcpBidLeadAdapter.PRESET_ID);
        userMcp.enable(userId, ByoMcpBidLeadAdapter.PRESET_ID, true);
    }

    @Test
    void unconfiguredUserGetsCleanStatusAndPlatformGatewayRemainsOffByDefault() {
        assertFalse(platformDisabled.isAvailable(8L), "Phase 2 platform gateway must be gated off by default");
        BidLeadStatus status = service.status(8L);
        assertFalse(status.available());
        assertEquals("unconfigured", status.mode());
        assertFalse(status.platformGatewayEnabled());
        assertThrows(IllegalStateException.class, () -> service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("法律顾问")))));
        verifyNoInteractions(http);
    }

    @Test
    void byoMcpSearchDetailAndStatusWorkWithoutProjectAndNeverLeakToken() throws Exception {
        enableQccTenderFor(8L);
        when(http.call(eq("https://agent.qcc.com/mcp/tender/stream"), eq(SECRET_TOKEN), eq("search_tenders"), anyMap(), anyMap(), any()))
                .thenReturn(Map.of("content", List.of(Map.of("type", "text", "text",
                        "{\"查询摘要\":{\"命中总数\":1},\"标讯列表\":[{\"标讯ID\":\"t-1\",\"标题\":\"法律顾问招标\",\"招采单位\":[{\"企业名称\":\"甲集团\"}],\"预算金额（元）\":\"500000\"}]}"))));
        when(http.call(eq("https://agent.qcc.com/mcp/tender/stream"), eq(SECRET_TOKEN), eq("get_tender_detail"), anyMap(), eq(Map.of("id", "t-1")), any()))
                .thenReturn(Map.of("content", List.of(Map.of("type", "text", "text",
                        "{\"标讯ID\":\"t-1\",\"标题\":\"法律顾问招标\",\"正文\":\"完整招标公告正文\",\"原文链接\":\"https://ggzy.example.cn/1\"}"))));

        BidLeadStatus status = service.status(8L);
        assertTrue(status.available());
        assertEquals("byo-mcp", status.mode());
        assertTrue(status.tools().contains("search_tenders"));

        BidLeadSearchQuery query = BidLeadService.queryFromMap(Map.of(
                "keywords", List.of("法律顾问"),
                "regions", List.of("广东省"),
                "industries", List.of("法律服务"),
                "budgetMin", 500000,
                "unsupportedExtraParam", "ignored-by-strict-schema"
        ));
        BidLeadSearchResult search = service.search(8L, query);
        assertEquals(1, search.leads().size());
        assertEquals("t-1", search.leads().get(0).leadId());
        assertEquals("甲集团", search.leads().get(0).buyer());

        LeadRecord detail = service.detail(8L, "t-1");
        assertEquals("完整招标公告正文", detail.fullText());
        assertEquals("https://ggzy.example.cn/1", detail.sourceUrl());

        ObjectMapper om = new ObjectMapper();
        String serialized = om.writeValueAsString(Map.of("status", status, "search", search, "detail", detail));
        assertFalse(serialized.contains(SECRET_TOKEN), "Token must never appear in status/search/detail responses");
        assertFalse(store.values().stream().anyMatch(v -> v.contains(SECRET_TOKEN)), "Token must stay encrypted at rest");
    }

    @Test
    void byoMcpErrorNeverSilentlyFallsBackToPaidPlatformGateway() {
        enableQccTenderFor(8L);
        PlatformGatewayBidLeadAdapter paidMock = mock(PlatformGatewayBidLeadAdapter.class);
        when(paidMock.isAvailable(8L)).thenReturn(true);
        when(paidMock.isFeatureEnabled()).thenReturn(true);
        BidLeadService dual = new BidLeadService(byoAdapter, paidMock);

        when(http.call(anyString(), anyString(), eq("search_tenders"), anyMap(), anyMap(), any()))
                .thenThrow(new PluginMcpException("upstream_error", 502, "QCC tender upstream failed"));

        PluginMcpException ex = assertThrows(PluginMcpException.class,
                () -> dual.search(8L, BidLeadService.queryFromMap(Map.of("keywords", List.of("法律服务")))));
        assertEquals("upstream_error", ex.code());
        verify(paidMock, never()).search(any(), any());
        verify(paidMock, never()).detail(any(), any());
    }

    @Test
    void supportsUnifiedQichachaPresetWhenItExposesTenderTools() {
        userMcp.save(8L, "qichacha", new UserMcpConnectionService.Update(null, "https://agent.qcc.com/mcp/unified/stream", null, SECRET_TOKEN));
        userMcp.test(8L, "qichacha");
        userMcp.enable(8L, "qichacha", true);
        when(http.call(eq("https://agent.qcc.com/mcp/unified/stream"), eq(SECRET_TOKEN), eq("search_tenders"), anyMap(), anyMap(), any()))
                .thenReturn(Map.of("content", List.of(Map.of("type", "text", "text", "# 标讯正文\n某公司法律服务采购"))));

        assertTrue(byoAdapter.hasOverride(8L));
        BidLeadSearchResult result = service.search(8L, BidLeadService.queryFromMap(Map.of("keywords", "法律服务")));
        assertTrue(result.rawFallback());
        assertEquals("byo-mcp:qichacha", result.provider());
    }

    @Test
    void connectionRevisionChangesWhenUnderlyingRevisionBumpsEvenWithIdenticalUrlAndTools() {
        // Dedicated qichacha-tender preset: same URL, same tool list, re-tested -> revision bumps -> connectionRevision MUST change
        enableQccTenderFor(8L);
        BidLeadStatus before = service.status(8L);
        assertTrue(before.available());
        assertFalse(before.connectionRevision().isBlank());

        userMcp.test(8L, ByoMcpBidLeadAdapter.PRESET_ID);
        BidLeadStatus afterRetest = service.status(8L);
        assertTrue(afterRetest.available());
        assertEquals(before.provider(), afterRetest.provider());
        assertEquals(before.tools(), afterRetest.tools());
        assertNotEquals(before.connectionRevision(), afterRetest.connectionRevision(),
                "Re-testing same URL/tools must produce a new connectionRevision via Connection.revision()");

        // Unified qichacha fallback preset: same URL/tools, re-tested -> connectionRevision MUST change
        userMcp.save(9L, "qichacha", new UserMcpConnectionService.Update(null, "https://agent.qcc.com/mcp/unified/stream", null, SECRET_TOKEN));
        userMcp.test(9L, "qichacha");
        userMcp.enable(9L, "qichacha", true);
        BidLeadStatus unifiedBefore = service.status(9L);
        assertTrue(unifiedBefore.available());
        assertEquals("byo-mcp:qichacha", unifiedBefore.provider());

        userMcp.test(9L, "qichacha");
        BidLeadStatus unifiedAfter = service.status(9L);
        assertTrue(unifiedAfter.available());
        assertEquals(unifiedBefore.provider(), unifiedAfter.provider());
        assertEquals(unifiedBefore.tools(), unifiedAfter.tools());
        assertNotEquals(unifiedBefore.connectionRevision(), unifiedAfter.connectionRevision(),
                "Unified qichacha fallback must also incorporate Connection.revision() into connectionRevision");
    }
}
