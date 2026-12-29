// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.account.AccountService;
import com.checkba.service.ai.LegalSourceCheck;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 法宝上游报错（Unknown tool 等）和网关 5xx/超时/不可达要换成明确的「法源暂时不可用」说明，而参数校验错误仍原样回给模型。 */
class LegalToolsVendorFailureTest {

    private static LegalTools toolsReturning(String upstream) {
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(any(), any(), any())).thenReturn(upstream);
        return new LegalTools(null, channel, null);
    }

    private static LegalTools toolsFailingWith(GatewayException error) {
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(any(), any(), any())).thenThrow(error);
        return new LegalTools(null, channel, null);
    }

    private static LegalTools toolsThroughGatewayReply(PlatformGatewayTransport.Reply reply) {
        PlatformGatewayTransport transport = mock(PlatformGatewayTransport.class);
        when(transport.send(anyString(), anyString(), any(), any(), any(), anyInt())).thenReturn(reply);
        AccountService account = mock(AccountService.class);
        AccountService.ConnectionSnapshot snap = new AccountService.ConnectionSnapshot(
                "https://example.test", "awdk_test", "fp-test", 1L);
        when(account.connectionSnapshot()).thenReturn(snap);
        when(account.isCurrentConnection(snap)).thenReturn(true);
        PlatformGatewayClient gateway = new PlatformGatewayClient(transport, account, null);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        PkulawChannel channel = new PkulawChannel(mock(McpClientService.class), resolver, gateway);
        return new LegalTools(null, channel, null);
    }

    @Test
    void upstreamUnknownToolBecomesVendorUnavailableMessage() {
        String out = toolsReturning("Error from MCP server: Unknown tool: get_article")
                .get_law_article("中华人民共和国民法典", "1082");

        assertTrue(out.startsWith("Error"), "必须判为失败：" + out);
        assertTrue(LegalTools.isVendorUnavailable(out), out);
        assertTrue(out.contains("Unknown tool: get_article"), "原因原文要保留：" + out);
        assertTrue(out.contains("flk.npc.gov.cn"), out);
        assertTrue(out.contains("未核实"), out);
    }

    @Test
    void validationErrorAndSuccessPassThroughUnchanged() {
        String validation = "Error from MCP server: 1 validation error for call[search_article] text Missing";
        assertEquals(validation, toolsReturning(validation).law_search("x"));
        assertEquals("第一千零八十二条 ...", toolsReturning("第一千零八十二条 ...").law_search("x"));
        assertFalse(LegalTools.isVendorUnavailable("第一千零八十二条 ..."));
    }

    @Test
    void pkulawToolsAreExposedForRunLevelDisable() {
        assertTrue(LegalTools.pkulawToolNames().containsAll(
                java.util.Set.of("law_search", "get_law_article", "case_search")));
    }

    @Test
    void noCredentialBecomesVendorUnavailable() {
        String out = toolsReturning("Error: MCP server has no credential: pkulaw-semantic").law_search("x");
        assertTrue(LegalTools.isVendorUnavailable(out), out);
        assertTrue(out.contains("has no credential"), out);
    }

    @ParameterizedTest
    @EnumSource(value = GatewayException.Kind.class, names = {
            "UPSTREAM_FAILED", "GATEWAY_UNREACHABLE", "MALFORMED", "SERVICE_DISABLED"
    })
    void gatewayUnavailableKindsTriggerVendorUnavailable(GatewayException.Kind kind) {
        String out = toolsFailingWith(new GatewayException(kind, "synthetic gateway error"))
                .get_law_article("中华人民共和国民法典", "1082");

        assertTrue(out.startsWith("Error"), "必须判为失败：" + out);
        assertTrue(LegalTools.isVendorUnavailable(out), "必须带 [pkulaw_unavailable]：" + out);
        assertTrue(out.contains("未核实"), out);
        assertTrue(out.contains("synthetic gateway error"), "原因要保留：" + out);
        assertNull(LegalSourceCheck.fromDatabase(
                "get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", out),
                "法源不可用回执不能被当成查到法条出处：" + kind);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 504, PlatformGatewayTransport.Reply.NETWORK_FAILURE})
    void gatewayHttp5xxTimeoutAndUnreachableFlowIntoVendorUnavailable(int status) {
        String body = status < 0 ? "" : "{\"error\":\"upstream_failed\",\"message\":\"gateway " + status + "\"}";
        if (status == 500) {
            body = "Internal Server Error";
        } else if (status == 503) {
            body = "{\"error\":\"service_disabled\",\"message\":\"service temporarily unavailable\"}";
        }
        String out = toolsThroughGatewayReply(new PlatformGatewayTransport.Reply(status, body))
                .law_search("民法典第1082条");

        assertTrue(out.startsWith("Error"), "status=" + status + " out=" + out);
        assertTrue(LegalTools.isVendorUnavailable(out), "status=" + status + " out=" + out);
        assertTrue(out.contains("未核实"), "status=" + status + " out=" + out);
    }

    @ParameterizedTest
    @EnumSource(value = GatewayException.Kind.class, names = {"NOT_CONNECTED", "UNAUTHORIZED", "NO_CREDITS"})
    void accountGatewayErrorsStillRethrow(GatewayException.Kind kind) {
        GatewayException thrown = assertThrows(GatewayException.class, () ->
                toolsFailingWith(new GatewayException(kind, "account error")).law_search("民法典"));
        assertEquals(kind, thrown.getKind());
    }

    @ParameterizedTest
    @EnumSource(value = GatewayException.Kind.class, names = {"BUDGET_EXCEEDED", "BAD_REQUEST"})
    void nonVendorGatewayErrorsKeepSoftSkipMessage(GatewayException.Kind kind) {
        String out = toolsFailingWith(new GatewayException(kind, "non-vendor error")).law_search("民法典");
        assertFalse(LegalTools.isVendorUnavailable(out), out);
        assertTrue(out.contains("法规检索本次不可用"), out);
    }
}
