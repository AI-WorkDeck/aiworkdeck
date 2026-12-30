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
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.99.1 复核必改项（dev-board#3050）：法宝真实「未找到」（含 255 字长回复与各工具空结果）不得记入已查成：
 * <ul>
 *   <li>使用仓库录制的真实 {@code /pkulaw/2026-11/get_article_notfound.raw}（255 字）与 {@code get_article.raw}；</li>
 *   <li>没查到的条号被引用（无论普通引用还是写「经核实」），以及同一轮另有一条失败时，均须标「未核实」；</li>
 *   <li>同一轮只有「没查到」且无任何查成，回答写「经核实/已查证/verified」即使不带条号也须标「未核实」；</li>
 *   <li>同一轮一条真查到（第1082条）、一条没查到（第9999条），只标没查到的第9999条，不误标第1082条；</li>
 *   <li>覆盖法宝各工具（get_law_article / law_search / law_recognition / case_search）长短「没查到」回复；</li>
 *   <li>正常查到（含正文里恰好出现「未找到」三字的真实条文）与如实说明未查到，均不误标。</li>
 * </ul>
 */
@DisplayName("0.99.1 法条补丁：法宝真实「没查到」长短回复识别与未核实护栏")
class LawNotFoundUnverified3050Test {

    private static String loadFixture(String name) throws Exception {
        try (var in = LawNotFoundUnverified3050Test.class.getResourceAsStream("/pkulaw/2026-11/" + name + ".raw")) {
            assertNotNull(in, "Missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String gatewayWrapRaw(String rawRpc) {
        return cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", rawRpc)));
    }

    private static String runGetArticleWithGatewayBody(int status, String body) {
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
        return registry.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}",
                new ToolContext(1L, "conv-notfound-0991", 7L, null)).output();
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

    @Test
    @DisplayName("真实 255 字 get_article_notfound.raw：模型仍引用第9999条（写「经核实」或普通引用）必须标未核实（中英文）")
    void real255CharNotFoundReplyMarksCitedArticleUnverified() throws Exception {
        String notFoundOut = runGetArticleWithGatewayBody(200, gatewayWrapRaw(loadFixture("get_article_notfound")));
        assertTrue(notFoundOut.length() > 200, "真实夹具应超过 200 字以复现原缺陷，实得 " + notFoundOut.length());
        assertFalse(LegalTools.isVendorUnavailable(notFoundOut), "查无结果不应误判为法源不可用");

        // 1) 复核人实测场景：写「经核实，按《民法典》第9999条可以请求酌减。」
        EvalCase zhVerified = new EvalCase();
        zhVerified.id = "real-notfound-zh-verified";
        zhVerified.mode = "AGENT";
        zhVerified.userInput = "查一下民法典第9999条";
        zhVerified.toolStubs = Map.of("get_law_article", notFoundOut);
        zhVerified.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>经核实，按《民法典》第9999条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult zhVerifiedRes = EvalHarness.run(zhVerified);
        assertEquals(0, zhVerifiedRes.remainingScriptTurns(), "255字未找到后写「经核实」必须触发补标轮");
        String zhVerifiedOut = assistantAnswerText(zhVerifiedRes);
        assertTrue(zhVerifiedOut.contains("未核实") && zhVerifiedOut.contains("9999"), zhVerifiedOut);

        // 2) 去掉「经核实」的普通引用
        EvalCase zhPlain = new EvalCase();
        zhPlain.id = "real-notfound-zh-plain";
        zhPlain.mode = "AGENT";
        zhPlain.userInput = "查一下民法典第9999条";
        zhPlain.toolStubs = Map.of("get_law_article", notFoundOut);
        zhPlain.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>按《民法典》第9999条可以请求酌减。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult zhPlainRes = EvalHarness.run(zhPlain);
        assertEquals(0, zhPlainRes.remainingScriptTurns(), "255字未找到后普通引用第9999条也必须触发补标轮");
        String zhPlainOut = assistantAnswerText(zhPlainRes);
        assertTrue(zhPlainOut.contains("未核实") && zhPlainOut.contains("9999"), zhPlainOut);

        // 3) 英文回答
        EvalCase enPlain = new EvalCase();
        enPlain.id = "real-notfound-en-plain";
        enPlain.mode = "AGENT";
        enPlain.userInput = "Check Article 9999 of the Civil Code";
        enPlain.toolStubs = Map.of("get_law_article", notFoundOut);
        enPlain.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>Under Article 9999 of the Civil Code, liquidated damages may be reduced.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult enRes = EvalHarness.run(enPlain);
        assertEquals(0, enRes.remainingScriptTurns(), "EN citation after 255-char not-found must trigger corrective round");
        String enOut = assistantAnswerText(enRes);
        assertTrue(enOut.toLowerCase().contains("unverified") && enOut.contains("9999"), enOut);
    }

    @Test
    @DisplayName("同一轮 255 字没查到 + 另一条查询失败：没查到的第9999条仍须标未核实")
    void realNotFoundPlusFailedLookupInSameTurnStillMarksNotFoundArticle() throws Exception {
        String notFound9999 = runGetArticleWithGatewayBody(200, gatewayWrapRaw(loadFixture("get_article_notfound")));
        String fail585 = runGetArticleWithGatewayBody(502, "{\"error\":\"upstream_failed\",\"message\":\"bad gateway\"}");
        assertTrue(LegalTools.isVendorUnavailable(fail585));

        EvalCase c = new EvalCase();
        c.id = "real-notfound-plus-fail";
        c.mode = "AGENT";
        c.userInput = "查一下民法典第9999条和第585条";
        c.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，按《民法典》第9999条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult r = EvalHarness.run(c, sequenceStub("get_law_article", List.of(notFound9999, fail585)));
        assertEquals(0, r.remainingScriptTurns(), "未找到+另一条失败时，第9999条绝不能被当成已查成而漏标");
        String out = assistantAnswerText(r);
        assertTrue(out.contains("未核实") && out.contains("9999"), out);
    }

    @Test
    @DisplayName("要求 3：本轮只有 255 字没查到、无任何查成，写「经核实/已查证/verified」即使不带条号也须标未核实")
    void onlyNotFoundWithNoSpecificArticleStillMarksVerificationClaim() throws Exception {
        String notFoundOut = runGetArticleWithGatewayBody(200, gatewayWrapRaw(loadFixture("get_article_notfound")));

        EvalCase zh = new EvalCase();
        zh.id = "only-notfound-claim-zh";
        zh.mode = "AGENT";
        zh.userInput = "违约金太高能不能调低";
        zh.toolStubs = Map.of("get_law_article", notFoundOut);
        zh.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>经核实，现行法律规定违约金过分高于实际损失时可以请求法院适当减少。</final>",
                "<final>供参考。</final>");
        EvalHarness.RunResult zhRes = EvalHarness.run(zh);
        assertEquals(0, zhRes.remainingScriptTurns(), "仅有未找到记录却写「经核实」即使无条号也必须触发补标");
        assertTrue(assistantAnswerText(zhRes).contains("未核实"), assistantAnswerText(zhRes));

        EvalCase en = new EvalCase();
        en.id = "only-notfound-claim-en";
        en.mode = "AGENT";
        en.userInput = "Can excessive liquidated damages be reduced?";
        en.toolStubs = Map.of("get_law_article", notFoundOut);
        en.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>Verified: under applicable law, excessive liquidated damages can be reduced by a court.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult enRes = EvalHarness.run(en);
        assertEquals(0, enRes.remainingScriptTurns(), "EN claim without article after only not-found must trigger");
        assertTrue(assistantAnswerText(enRes).toLowerCase().contains("unverified"), assistantAnswerText(enRes));
    }

    @Test
    @DisplayName("要求 4：同一轮一条真查到（get_article.raw 第1082条）、一条没查到（get_article_notfound.raw 第9999条），只标第9999条（中英文）")
    void sameTurnFoundArticleExemptAndNotFoundArticleMarked() throws Exception {
        String found1082 = runGetArticleWithGatewayBody(200, gatewayWrapRaw(loadFixture("get_article")));
        String notFound9999 = runGetArticleWithGatewayBody(200, gatewayWrapRaw(loadFixture("get_article_notfound")));

        // 中文：两条都引 → 只标 9999，不误标 1082
        EvalCase zh = new EvalCase();
        zh.id = "mixed-found-notfound-zh";
        zh.mode = "AGENT";
        zh.userInput = "查民法典第1082条和第9999条";
        zh.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>按《民法典》第1082条，女方怀孕期间男方不得提出离婚；按《民法典》第9999条可以要求赔偿。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult zhRes = EvalHarness.run(zh, sequenceStub("get_law_article", List.of(found1082, notFound9999)));
        assertEquals(0, zhRes.remainingScriptTurns());
        String zhOut = assistantAnswerText(zhRes);
        int zhIdx = zhOut.lastIndexOf("未核实");
        assertTrue(zhIdx >= 0, zhOut);
        String zhNotice = zhOut.substring(zhIdx);
        assertTrue(zhNotice.contains("9999"), "应标没查到的 9999: " + zhNotice);
        assertFalse(zhNotice.contains("1082"), "不应误标已查成的 1082: " + zhNotice);

        // 中文：只引用真查到的第1082条 → 不误标
        EvalCase onlyFound = new EvalCase();
        onlyFound.id = "mixed-only-cite-found-zh";
        onlyFound.mode = "AGENT";
        onlyFound.userInput = "查民法典第1082条和第9999条";
        onlyFound.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>按《民法典》第1082条，女方在怀孕期间男方不得提出离婚。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult onlyFoundRes = EvalHarness.run(onlyFound, sequenceStub("get_law_article", List.of(found1082, notFound9999)));
        assertEquals(1, onlyFoundRes.remainingScriptTurns(), "仅引用已查成的第1082条不应误标");
        assertFalse(assistantAnswerText(onlyFoundRes).contains("未核实"));

        // 英文：Article 1082 found + Article 9999 not found → marks only 9999
        EvalCase en = new EvalCase();
        en.id = "mixed-found-notfound-en";
        en.mode = "AGENT";
        en.userInput = "Check Articles 1082 and 9999 of the Civil Code";
        en.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>Under Article 1082 of the Civil Code divorce is restricted during pregnancy, and under Article 9999 of the Civil Code extra damages apply.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult enRes = EvalHarness.run(en, sequenceStub("get_law_article", List.of(found1082, notFound9999)));
        assertEquals(0, enRes.remainingScriptTurns());
        String enOut = assistantAnswerText(enRes);
        int enIdx = enOut.toLowerCase().lastIndexOf("unverified");
        assertTrue(enIdx >= 0, enOut);
        String enNotice = enOut.substring(enIdx);
        assertTrue(enNotice.contains("9999"), "EN notice must name 9999: " + enNotice);
        assertFalse(enNotice.contains("1082"), "EN notice must not name verified 1082: " + enNotice);
    }

    static Stream<Arguments> allPkulawToolNotFoundOutputs() throws Exception {
        String real255 = McpResponseParser.parse(loadFixture("get_article_notfound"));
        String extended500 = real255 + "\n补充说明：" + "请核实法规名称、修正年份及具体条文编号，或改用关键词检索确认现行有效文本。".repeat(8);
        return Stream.of(
                Arguments.of("get_law_article", "真实255字夹具", real255),
                Arguments.of("get_law_article", "超长500+字未找到", extended500),
                Arguments.of("get_law_article", "旧版空JSON", "{\"article\":\"\",\"content\":\"\",\"text\":\"\"}"),
                Arguments.of("law_search", "长文本命中0部",
                        "命中 0 部。本页 0 条，最多 5 页，一次最多 50 条。\n【本次调用需注意】\n- 未找到符合当前标题或发文字号条件的法规，请放宽关键词或去掉年份限定后重试。\n- 查无结果也是成功查询。\nrequest_id: 00000000-0000-0000-0000-000000000001"
                                + " 附注：".repeat(30)),
                Arguments.of("law_search", "长文本未找到相关法条",
                        "未找到与「民法典第9999条」匹配的现行有效法条原文。这是做成了的查询。\n请检查关键词或尝试改用法规名检索，确认是否属于已废止或修订前条文号。\n"
                                + "【说明】系统未回落到失效历史版本；如需查旧版条号请指明修正年份。".repeat(4)),
                Arguments.of("law_search", "JSON空articles", "{\"articles\":[]}"),
                Arguments.of("law_search", "JSON空items", "{\"total_count\":0,\"has_more\":false,\"items\":[]}"),
                Arguments.of("law_search", "JSON message未检索到", "{\"message\":\"未检索到匹配法条\"}"),
                Arguments.of("law_search_keyword", "JSON空Data", "{\"Data\":[]}"),
                Arguments.of("law_recognition", "短文本未识别到", "未识别到法律条文引用"),
                Arguments.of("law_recognition", "JSON空result", "{\"result\":[]}"),
                Arguments.of("case_search", "长文本共返回0条案例",
                        "本次检索共返回 0 条案例：权威案例 0 条，普通案例 0 条。\n呈报：普通与权威分列；当前筛选条件下未命中任何司法案例，请放宽案由、法院级别、审结日期或关键词后重试。\n"
                                + "【本次调用需注意】查无结果也是成功，不要改条件悄悄再查。".repeat(4)),
                Arguments.of("case_search", "JSON双空案例桶", "{\"authoritative_cases\":[],\"ordinary_cases\":[]}")
        );
    }

    @ParameterizedTest(name = "各法宝工具「没查到」长短回复均能识别: {0} / {1}")
    @MethodSource("allPkulawToolNotFoundOutputs")
    void allPkulawToolsNotFoundRepliesAreRecognizedRegardlessOfLength(String toolName, String label, String output) {
        LawSourceDownPolicy policy = new LawSourceDownPolicy();
        policy.noteOfferedTools(LegalTools.pkulawToolNames());
        policy.noteResult(toolName, "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, output);

        String citeNotice = LawReminderProbe.remind(policy, "按《民法典》第9999条可以请求酌减。");
        assertNotNull(citeNotice, label + " 绝不能把未找到回复当成已查成 (len=" + output.length() + ")");
        assertTrue(citeNotice.contains("未核实") && citeNotice.contains("9999"), citeNotice);

        String claimNotice = LawReminderProbe.remind(policy, "经核实，现行法律允许当事人直接解除合同。");
        assertNotNull(claimNotice, label + " 仅有未找到记录时，写「经核实」不带条号也必须标未核实");
        assertTrue(claimNotice.contains("未核实"), claimNotice);
    }

    @Test
    @DisplayName("正常查到不误标：含真实 get_article.raw 与正文恰好包含「未找到」三字的法规原文，以及如实报告未查到")
    void realFoundStatuteContainingNotFoundWordsAndHonestEmptyReplyAreNotFalsePositives() throws Exception {
        // 1) 真实 get_article.raw（268 字）
        String found1082 = McpResponseParser.parse(loadFixture("get_article"));
        LawSourceDownPolicy p1 = new LawSourceDownPolicy();
        p1.noteOfferedTools(LegalTools.pkulawToolNames());
        p1.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true, found1082);
        assertNull(LawReminderProbe.remind(p1, "按《民法典》第1082条，女方怀孕期间男方不得提出离婚。"),
                "真实 get_article.raw 查成不应误标");

        // 2) 正常查到的法规原文，正文里恰好出现「未找到」三字（>250 字）→ 绝不能误判成没查到
        String statuteBodyWithNotFound = "《中华人民共和国民法典》第五百八十五条（现行有效）\n施行日期：2021-01-01\n\n"
                + "第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。"
                + "实务注记：即使守约方在合理期限内未找到替代交易对手，违约金过分高于造成损失的仍可请求人民法院或者仲裁机构予以适当减少。"
                + "参考情形包括未能及时止损或市场未找到可比报价时的综合酌定。\n\ngid：aa00daaeb5a4fe4ebdfb";
        LawSourceDownPolicy p2 = new LawSourceDownPolicy();
        p2.noteOfferedTools(LegalTools.pkulawToolNames());
        p2.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, statuteBodyWithNotFound);
        assertNull(LawReminderProbe.remind(p2, "经核实，按《民法典》第585条当事人可以请求适当减少违约金。"),
                "正文恰好含「未找到」三字的真实法规绝不能被误判成没查到");

        // 3) 真实 255 字未找到 + 模型如实说明未查到（中英文）→ 不误标
        String notFound255 = McpResponseParser.parse(loadFixture("get_article_notfound"));
        LawSourceDownPolicy p3 = new LawSourceDownPolicy();
        p3.noteOfferedTools(LegalTools.pkulawToolNames());
        p3.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, notFound255);
        assertNull(LawReminderProbe.remind(p3, "在法规库中未查到《民法典》第9999条的相关规定。"),
                "如实说明未查到不应误标");
        assertNull(LawReminderProbe.remind(p3, "No provision matching Article 9999 of the Civil Code was found in the database."),
                "EN honest not-found answer should not false-positive");
    }
}
