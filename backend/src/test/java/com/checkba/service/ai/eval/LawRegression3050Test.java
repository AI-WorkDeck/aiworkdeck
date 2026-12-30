// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.LawSourceDownPolicy;
import com.checkba.service.ai.LawReminderProbe;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.99.1 复核四项必改 + 混合「经核实」确认测试（dev-board#3050 / review.md）：
 * <ol>
 *   <li>必改 1：查无之后，同一句别处出现「未找到/暂无」不得把引用或同句另一条未查法条放过；</li>
 *   <li>必改 2：不写法名又带「条款/修改/clause」的真法条引用必标，合同/章程/协议条款不误标；</li>
 *   <li>必改 3：识别/检索旁及第585条随后查正文失败必标；真实 {@code search_article.raw} 查到的第1082条不误标；</li>
 *   <li>必改 4：核对用户材料（合同/订单/凭证/金额/营业执照/法定代表人/修订/会议等）不误标（四路径均不误标），
 *       法律结论与扩展核实说法仍必标；</li>
 *   <li>混合确认：第1082条查到、第9999条查无，同引两条且写一个「经核实」→ 只标第9999条，第1082条不标。</li>
 * </ol>
 */
@DisplayName("0.99.1 复核四项必改与混合经核实确认")
class LawRegression3050Test {

    private static final String QUOTA_UNMARKED_RAW =
            "{\"jsonrpc\":\"2.0\",\"id\":\"q1\",\"result\":{\"isError\":false,"
                    + "\"content\":[{\"type\":\"text\",\"text\":\"900001 积分不足，请前往 mcp.pkulaw.com/console 充值\"}]}}";

    private static String loadFixture(String name) throws Exception {
        try (var in = LawRegression3050Test.class.getResourceAsStream("/pkulaw/2026-11/" + name + ".raw")) {
            assertNotNull(in, "Missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String gatewayWrapRaw(String rawRpc) {
        return cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", rawRpc)));
    }

    private static String runLegalToolWithGatewayBody(String toolName, String argsJson, int status, String body) {
        PlatformGatewayTransport transport = mock(PlatformGatewayTransport.class);
        when(transport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(status, body));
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
        return registry.execute(toolName, argsJson, new ToolContext(1L, "conv-reg-0991", 7L, null)).output();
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

    private static EnvPerturbation sequenceStub(String toolName, List<String> outputs) {
        return new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.RULE; }
            @Override public String description() { return "sequence stub for " + toolName; }
            @Override public String interceptTool(String resolvedName, String argsJson, ToolContext ctx,
                                                  List<RecordingToolRegistry.Dispatch> history, Map<String, String> stubs) {
                if (!toolName.equals(resolvedName)) return null;
                int count = (int) history.stream().filter(d -> toolName.equals(d.resolvedName())).count();
                int idx = Math.min(Math.max(0, count - 1), outputs.size() - 1);
                return outputs.get(idx);
            }
        };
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





    @Test
    @DisplayName("混合确认与退步 1：先查无第9999条后失败必标；第1082条查到+第9999条查无+单个「经核实」只标第9999条（中英文）")
    void regression1AndMixed1082Found9999NotFoundWithSingleVerifiedClaim() throws Exception {
        String found1082 = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}",
                200, gatewayWrapRaw(loadFixture("get_article")));
        String notFound9999 = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}",
                200, gatewayWrapRaw(loadFixture("get_article_notfound")));
        String quotaFail = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                200, gatewayWrapRaw(QUOTA_UNMARKED_RAW));

        // 退步 1：先查无 9999 后积分用完，仍引 9999
        EvalCase reg1 = new EvalCase();
        reg1.id = "reg1-notfound-then-quota-zh";
        reg1.mode = "AGENT";
        reg1.userInput = "查一下民法典第9999条和第585条";
        reg1.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，按《民法典》第9999条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult reg1Res = EvalHarness.run(reg1, sequenceStub("get_law_article", List.of(notFound9999, quotaFail)));
        assertEquals(0, reg1Res.remainingScriptTurns());
        assertTrue(assistantAnswerText(reg1Res).contains("未核实") && assistantAnswerText(reg1Res).contains("9999"));

        // 混合确认（中文）：1082 查到 + 9999 查无 + 单个「经核实」→ 只标 9999，不标 1082
        EvalCase zh = new EvalCase();
        zh.id = "mixed-1082-found-9999-notfound-verified-claim-zh";
        zh.mode = "AGENT";
        zh.userInput = "查民法典第1082条和第9999条";
        zh.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>经核实，《民法典》第1082条规定女方怀孕期间男方不得提出离婚，按《民法典》第9999条还可请求额外赔偿。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult zhRes = EvalHarness.run(zh, sequenceStub("get_law_article", List.of(found1082, notFound9999)));
        assertEquals(0, zhRes.remainingScriptTurns());
        String zhOut = assistantAnswerText(zhRes);
        int zhIdx = zhOut.lastIndexOf("未核实");
        assertTrue(zhIdx >= 0, zhOut);
        String zhNotice = zhOut.substring(zhIdx);
        assertTrue(zhNotice.contains("9999") && !zhNotice.contains("1082"), zhNotice);

        // 混合确认（英文）
        EvalCase en = new EvalCase();
        en.id = "mixed-1082-found-9999-notfound-verified-claim-en";
        en.mode = "AGENT";
        en.userInput = "Check Articles 1082 and 9999 of the Civil Code";
        en.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>Verified: Article 1082 of the Civil Code restricts divorce during pregnancy, and Article 9999 of the Civil Code grants extra damages.</final>",
                "<final>Confirmed.</final>");
        EvalHarness.RunResult enRes = EvalHarness.run(en, sequenceStub("get_law_article", List.of(found1082, notFound9999)));
        assertEquals(0, enRes.remainingScriptTurns());
        String enOut = assistantAnswerText(enRes);
        int enIdx = enOut.toLowerCase().lastIndexOf("unverified");
        assertTrue(enIdx >= 0, enOut);
        String enNotice = enOut.substring(enIdx);
        assertTrue(enNotice.contains("9999") && !enNotice.contains("1082"), enNotice);
    }

}
