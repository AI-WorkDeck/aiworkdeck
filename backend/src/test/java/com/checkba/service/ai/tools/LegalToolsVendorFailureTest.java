// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.AppLanguageService;
import com.checkba.service.LangText;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.LegalSourceCheck;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    private static void useLanguage(boolean english) {
        AppLanguageService app = mock(AppLanguageService.class);
        when(app.isEnglish()).thenReturn(english);
        when(app.language()).thenReturn(english ? "en-US" : "zh-CN");
        LangText.register(app);
    }

    private static String rpc(boolean isError, String text) {
        return cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", cn.hutool.json.JSONUtil.toJsonStr(
                Map.of("jsonrpc", "2.0", "id", "1", "result",
                        Map.of("isError", isError, "content", java.util.List.of(Map.of("type", "text", "text", text))))))));
    }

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
    @CsvSource({"BUDGET_EXCEEDED,false", "BUDGET_EXCEEDED,true", "BAD_REQUEST,false", "BAD_REQUEST,true"})
    void nonVendorGatewayErrorsKeepLocalizedSoftSkipAndAreNeverSources(GatewayException.Kind kind, boolean english) {
        useLanguage(english);
        String detail = "non-vendor error " + "x".repeat(420);
        String out = toolsFailingWith(new GatewayException(kind, detail)).law_search("民法典");
        assertFalse(LegalTools.isVendorUnavailable(out), out);
        assertTrue(out.startsWith(english ? "Statute lookup is unavailable this time: " : "法规检索本次不可用："), out);
        assertNull(LegalSourceCheck.fromDatabase(
                "get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", out),
                "预算上限/请求不合法跳过说明不能被当成出处：" + kind + " english=" + english);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "900001 积分不足，请前往 mcp.pkulaw.com/console 充值",
            "{\"code\":900001,\"message\":\"积分不足，请前往 mcp.pkulaw.com/console 充值\"}",
            "积分不足，请前往 mcp.pkulaw.com/console 充值",
            "法宝积分已用完，请充值后再试"
    })
    void pkulawCreditsExhaustedWithoutErrorFlagIsMarkedVendorUnavailableAndNotASource(String payload) {
        String out = toolsThroughGatewayReply(new PlatformGatewayTransport.Reply(200, rpc(false, payload)))
                .get_law_article("中华人民共和国民法典", "585");
        assertTrue(out.startsWith("Error"), "应判失败：" + out);
        assertTrue(LegalTools.isVendorUnavailable(out), "无 isError 标记的法宝积分用完也应带不可用标记：" + out);
        assertTrue(out.contains("未核实"), out);
        assertNull(LegalSourceCheck.fromDatabase(
                "get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", out));
    }

    @Test
    void normalArticleOrCaseMentioningPointsOrAmountIsNotMistakenForPkulawExhausted() {
        String body = "案情：原告主张其会员积分不足无法兑换，请求赔偿900001元。本院依据《民法典》第五百八十五条予以酌减。";
        String out = toolsThroughGatewayReply(new PlatformGatewayTransport.Reply(200, rpc(false, body)))
                .get_law_article("中华人民共和国民法典", "585");
        assertFalse(LegalTools.isVendorUnavailable(out), "正常法条/案例正文不能误判：" + out);
        assertEquals(body, out);
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void platformErrorsDoNotBlamePkulawAndNeverContradictDoNotRetry(boolean english) {
        useLanguage(english);
        // 平台服务自身出错：503 / 500 / 不可达，不写成「北大法宝法源暂时不可用」，也不带「请稍后重试」
        for (PlatformGatewayTransport.Reply reply : java.util.List.of(
                new PlatformGatewayTransport.Reply(503, "{\"error\":\"service_disabled\"}"),
                new PlatformGatewayTransport.Reply(500, "Internal Server Error"),
                new PlatformGatewayTransport.Reply(PlatformGatewayTransport.Reply.NETWORK_FAILURE, ""))) {
            String out = toolsThroughGatewayReply(reply).get_law_article("中华人民共和国民法典", "585");
            assertTrue(LegalTools.isVendorUnavailable(out), out);
            assertFalse(out.contains("北大法宝法源暂时不可用"), "平台自身错误不应归咎法宝：" + out);
            assertFalse(out.contains("PKULaw legal source is temporarily unavailable"), "平台自身错误不应归咎法宝：" + out);
            assertFalse(out.contains("请稍后重试") || out.contains("稍候重试"), "不应与不要重试自相矛盾：" + out);
            assertFalse(out.toLowerCase(java.util.Locale.ROOT).contains("try again later")
                    || out.toLowerCase(java.util.Locale.ROOT).contains("retry shortly"), "不应与不要重试自相矛盾：" + out);
        }

        // 上游/网关387返回带「请稍后重试」时，回给模型的文字也要去掉「请稍后重试」
        String from387 = toolsThroughGatewayReply(new PlatformGatewayTransport.Reply(
                200, rpc(true, "法规和案例检索暂时不可用，本次未扣费，请稍后重试。")))
                .get_law_article("中华人民共和国民法典", "585");
        assertTrue(LegalTools.isVendorUnavailable(from387), from387);
        assertFalse(from387.contains("请稍后重试"), "不应出现请稍后重试与不要重试并存：" + from387);

        // in_flight 带「稍候重试」/「retry shortly」时也不矛盾
        String inFlight = toolsThroughGatewayReply(new PlatformGatewayTransport.Reply(
                409, "{\"error\":\"in_flight\"}"))
                .get_law_article("中华人民共和国民法典", "585");
        assertTrue(LegalTools.isVendorUnavailable(inFlight), inFlight);
        assertFalse(inFlight.contains("稍候重试") || inFlight.toLowerCase(java.util.Locale.ROOT).contains("retry shortly"),
                "不应出现稍候重试与不要重试并存：" + inFlight);
    }
}
