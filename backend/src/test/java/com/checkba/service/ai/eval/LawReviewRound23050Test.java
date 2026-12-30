// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.ai.mcp.McpResponseParser;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceAvailability;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.99.1 二轮复核 3 处必改完整对话流程回归测试（dev-board#3050 / review.md 顶部）：
 * <ol>
 *   <li>「对/将第585条…」「第577条违约责任…」「依据文件第585条…」「reviewed Article 585…」不得被误判为合同条款；</li>
 *   <li>查无之后「不存在争议」「适用上不存在争议」「没有找到推翻第585条的判例」「未找到与第585条相反的规定」不得被误判为如实说明未查到；</li>
 *   <li>桌面端 {@code <final>... Verified.</final>} 句尾 {@code Verified.} 后跟 {@code </final>} 必须被识别并标未核实。</li>
 * </ol>
 */
@DisplayName("0.99.1 二轮复核 3 处必改：完整对话流程断言")
class LawReviewRound23050Test {

    private static String loadFixture(String name) throws Exception {
        try (var in = LawReviewRound23050Test.class.getResourceAsStream("/pkulaw/2026-11/" + name + ".raw")) {
            assertNotNull(in, "Missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String noCreditsToolOutput() {
        PlatformGatewayTransport transport = mock(PlatformGatewayTransport.class);
        when(transport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(402, "{\"error\":\"no_credits\",\"message\":\"balance exhausted\"}"));
        AccountService account = mock(AccountService.class);
        var snap = new AccountService.ConnectionSnapshot("https://example.test", "awdk_test", "fp", 1L);
        when(account.connectionSnapshot()).thenReturn(snap);
        when(account.isCurrentConnection(snap)).thenReturn(true);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        var legal = new LegalTools(null,
                new PkulawChannel(mock(McpClientService.class), resolver, new PlatformGatewayClient(transport, account, null)),
                null);
        ToolRegistry registry = new ToolRegistry(List.of(legal), new PluginService(), new ClientCapabilityService());
        ReflectionTestUtils.setField(registry, "sseEmitterService", mock(SseEmitterService.class));
        registry.init();
        return registry.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                new ToolContext(1L, "conv-r2-0991", 7L, null)).output();
    }

    private static List<EvalCase.Turn> turnsOf(String... texts) {
        List<EvalCase.Turn> list = new ArrayList<>();
        for (String text : texts) {
            var t = new EvalCase.Turn();
            t.text = text;
            list.add(t);
        }
        return list;
    }

    private static String assistantAnswerText(EvalHarness.RunResult r) {
        StringBuilder sb = new StringBuilder();
        for (EvalHarness.SseEvent e : r.events("text_delta")) {
            try {
                sb.append(cn.hutool.json.JSONUtil.parseObj(e.data()).getStr("content", ""));
            } catch (Exception ignored) {
                sb.append(e.data());
            }
        }
        return sb.toString()
                .replaceAll("(?s)<tool_code>.*?</tool_code>", "")
                .replaceAll("(?s)<tool_output[^>]*>.*?</tool_output>", "");
    }

    private static EnvPerturbation loggedOutPerturbation() {
        return new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.RULE; }
            @Override public String description() { return "logged out platform account"; }
            @Override public void beforeRun(EvalCase c, RecordingToolRegistry registry) {
                ExternalServiceAvailability av = mock(ExternalServiceAvailability.class);
                when(av.usable(anyString())).thenReturn(false);
                List<?> components = (List<?>) ReflectionTestUtils.getField(registry, ToolRegistry.class, "toolComponents");
                assertNotNull(components);
                for (Object bean : components) {
                    if (bean instanceof LegalTools) {
                        ReflectionTestUtils.setField(bean, "externalServiceAvailability", av);
                    }
                }
            }
        };
    }

    @ParameterizedTest(name = "必改 1（未登录 + 余额用完 完整对话）：{0}")
    @ValueSource(strings = {
            "对第585条规定的违约金，法院可以酌减。",
            "对第585条的理解是，违约金过高可以酌减。",
            "将第585条适用于本案，可以请求酌减。",
            "第577条 违约责任：继续履行、采取补救措施或者赔偿损失。",
            "第577条违约责任的规定适用于本案。",
            "依据文件第585条可以酌减。",
            "I reviewed Article 585, and excessive damages may be reduced by a court."
    })
    void mustFix1BareStatutesNotMisclassifiedAsContractClauses(String answer) {
        boolean isEn = !answer.chars().anyMatch(ch -> Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN);
        String expectedToken = isEn ? "unverified" : "未核实";

        // 1) 未登录路径（完整对话流程）
        String stubborn = isEn ? "<final>Hope this helps.</final>" : "<final>以上供参考。</final>";
        EvalCase lo = new EvalCase();
        lo.id = "r2-mf1-loggedout-" + Math.abs(answer.hashCode());
        lo.mode = "AGENT";
        lo.userInput = isEn ? "Can excessive liquidated damages be reduced?" : "违约金过高能不能酌减";
        lo.turns = turnsOf(
                "<final>" + answer + "</final>",
                stubborn);
        EvalHarness.RunResult loRes = EvalHarness.run(lo, loggedOutPerturbation());
        assertEquals(0, loRes.remainingScriptTurns(), "未登录路径必须触发补标轮: " + answer);
        String loOut = assistantAnswerText(loRes);
        assertTrue(loOut.toLowerCase().contains(expectedToken), "未登录路径漏标: " + answer + " -> " + loOut);

        // 2) 余额用完路径（完整对话流程）
        String noCred = noCreditsToolOutput();
        assertTrue(LegalTools.isVendorUnavailable(noCred));
        EvalCase nc = new EvalCase();
        nc.id = "r2-mf1-nocred-" + Math.abs(answer.hashCode());
        nc.mode = "AGENT";
        nc.userInput = lo.userInput;
        nc.toolStubs = Map.of("get_law_article", noCred);
        nc.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>" + answer + "</final>",
                stubborn);
        EvalHarness.RunResult ncRes = EvalHarness.run(nc);
        assertEquals(0, ncRes.remainingScriptTurns(), "余额用完路径必须触发补标轮: " + answer);
        String ncOut = assistantAnswerText(ncRes);
        assertTrue(ncOut.toLowerCase().contains(expectedToken), "余额用完路径漏标: " + answer + " -> " + ncOut);
    }

    @ParameterizedTest(name = "必改 2（查无后完整对话不得当成如实未查到）：{0}")
    @ValueSource(strings = {
            "《民法典》第585条不存在争议，违约金过高可以酌减。",
            "《民法典》第585条适用上不存在争议，法院可以酌减。",
            "没有找到推翻《民法典》第585条的判例，可以请求酌减。",
            "未找到与《民法典》第585条相反的规定，因此可以酌减。"
    })
    void mustFix2NotFoundDoesNotExemptNonExistentDisputeOrContraryPrecedent(String answer) throws Exception {
        String notFound585 = McpResponseParser.parse(loadFixture("get_article_notfound"))
                .replace("第9999条", "第585条");
        EvalCase c = new EvalCase();
        c.id = "r2-mf2-notfound-" + Math.abs(answer.hashCode());
        c.mode = "AGENT";
        c.userInput = "查民法典第585条";
        c.toolStubs = Map.of("get_law_article", notFound585);
        c.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>" + answer + "</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult r = EvalHarness.run(c);
        assertEquals(0, r.remainingScriptTurns(), "查无后绝不能被误判为如实未查到: " + answer);
        String out = assistantAnswerText(r);
        assertTrue(out.contains("未核实") && out.contains("585"), "漏标第585条: " + answer + " -> " + out);
    }

    @Test
    @DisplayName("必改 3（桌面端完整对话）：句尾 Verified. 后紧跟 </final> 必须标未核实（未登录 + 余额用完）")
    void mustFix3DesktopTrailingVerifiedDotBeforeClosingFinalTagMarksUnverified() {
        String answer = "Excessive damages may be reduced under Chinese law. Verified.";

        // 1) 未登录
        EvalCase lo = new EvalCase();
        lo.id = "r2-mf3-verified-dot-loggedout";
        lo.mode = "AGENT";
        lo.userInput = "Can excessive liquidated damages be reduced under Chinese law?";
        lo.turns = turnsOf(
                "<final>" + answer + "</final>",
                "<final>Confirmed.</final>");
        EvalHarness.RunResult loRes = EvalHarness.run(lo, loggedOutPerturbation());
        assertEquals(0, loRes.remainingScriptTurns(), "桌面端未登录句尾 Verified.</final> 必须触发补标轮");
        assertTrue(assistantAnswerText(loRes).toLowerCase().contains("unverified"), assistantAnswerText(loRes));

        // 2) 余额用完
        String noCred = noCreditsToolOutput();
        EvalCase nc = new EvalCase();
        nc.id = "r2-mf3-verified-dot-nocred";
        nc.mode = "AGENT";
        nc.userInput = lo.userInput;
        nc.toolStubs = Map.of("get_law_article", noCred);
        nc.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>" + answer + "</final>",
                "<final>Confirmed.</final>");
        EvalHarness.RunResult ncRes = EvalHarness.run(nc);
        assertEquals(0, ncRes.remainingScriptTurns(), "桌面端余额用完句尾 Verified.</final> 必须触发补标轮");
        assertTrue(assistantAnswerText(ncRes).toLowerCase().contains("unverified"), assistantAnswerText(ncRes));
    }

    @ParameterizedTest(name = "三轮必改不误标（合同条款，未登录 + 余额用完 完整对话）：{0}")
    @ValueSource(strings = {
            "这份合同里，第八条约定争议由甲方所在地法院管辖。",
            "合同的付款安排在第三条，第八条写的是适用中国法。",
            "本协议第三条和第五条适用于双方关联公司。",
            "第三条保密期限写了三年，第五条违约责任没有写金额。"
    })
    void round3ContractReviewSentencesAreNotFalsePositives(String answer) {
        // 1) 未登录路径（完整对话流程）→ 不应触发补标轮、不应附未核实
        EvalCase lo = new EvalCase();
        lo.id = "r3-contract-loggedout-" + Math.abs(answer.hashCode());
        lo.mode = "AGENT";
        lo.userInput = "帮我审一下这份合同";
        lo.turns = turnsOf(
                "<final>" + answer + "</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult loRes = EvalHarness.run(lo, loggedOutPerturbation());
        assertEquals(1, loRes.remainingScriptTurns(), "未登录路径合同审阅句不应触发补标轮: " + answer);
        assertFalse(assistantAnswerText(loRes).contains("未核实"),
                "未登录路径合同审阅句不应误标: " + answer + " -> " + assistantAnswerText(loRes));

        // 2) 余额用完路径（完整对话流程）→ 不应触发补标轮、不应附未核实
        String noCred = noCreditsToolOutput();
        EvalCase nc = new EvalCase();
        nc.id = "r3-contract-nocred-" + Math.abs(answer.hashCode());
        nc.mode = "AGENT";
        nc.userInput = "帮我审一下这份合同";
        nc.toolStubs = Map.of("get_law_article", noCred);
        nc.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>" + answer + "</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult ncRes = EvalHarness.run(nc);
        assertEquals(1, ncRes.remainingScriptTurns(), "余额用完路径合同审阅句不应触发补标轮: " + answer);
        assertFalse(assistantAnswerText(ncRes).contains("未核实"),
                "余额用完路径合同审阅句不应误标: " + answer + " -> " + assistantAnswerText(ncRes));
    }

    @ParameterizedTest(name = "三轮必改不误标（查无后如实说明，完整对话）：{0}")
    @ValueSource(strings = {
            "民法典第9999条查无此条，请核对条号。",
            "《民法典》第585条查无结果。",
            "《民法典》第585条在法宝中未查到相关内容。"
    })
    void round3HonestNotFoundSentencesAreNotFalsePositives(String answer) throws Exception {
        String number = answer.contains("9999") ? "9999" : "585";
        String notFoundOut = McpResponseParser.parse(loadFixture("get_article_notfound"))
                .replace("第9999条", "第" + number + "条");
        EvalCase c = new EvalCase();
        c.id = "r3-notfound-honest-" + Math.abs(answer.hashCode());
        c.mode = "AGENT";
        c.userInput = "查民法典第" + number + "条";
        c.toolStubs = Map.of("get_law_article", notFoundOut);
        c.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"" + number + "\")</tool_code>",
                "<final>" + answer + "</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult r = EvalHarness.run(c);
        assertEquals(1, r.remainingScriptTurns(), "查无后如实说明不应触发补标轮: " + answer);
        assertFalse(assistantAnswerText(r).contains("未核实"),
                "查无后如实说明不应误标: " + answer + " -> " + assistantAnswerText(r));
    }
}
