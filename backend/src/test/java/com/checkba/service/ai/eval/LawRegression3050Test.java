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
    @DisplayName("必改 1：查无之后同一句别处含「未找到/暂无」或同句另引未查法条必标；直接如实说明本条未查到仍不误标")
    void mustFix1PerCitationHonestNotFoundDoesNotBypassOtherClausesOrUncitedArticles() throws Exception {
        String notFound9999 = McpResponseParser.parse(loadFixture("get_article_notfound"));
        String found1082 = McpResponseParser.parse(loadFixture("get_article"));

        // 1a) 「《民法典》第9999条规定违约金过高可以酌减，合同里未找到相反约定。」
        EvalCase c1 = new EvalCase();
        c1.id = "mf1-contract-notfound-in-other-clause";
        c1.mode = "AGENT";
        c1.userInput = "查民法典第9999条";
        c1.toolStubs = Map.of("get_law_article", notFound9999);
        c1.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>《民法典》第9999条规定违约金过高可以酌减，合同里未找到相反约定。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult r1 = EvalHarness.run(c1);
        assertEquals(0, r1.remainingScriptTurns(), "合同里未找到相反约定绝不能替第9999条豁免");
        String out1 = assistantAnswerText(r1);
        assertTrue(out1.contains("未核实") && out1.contains("9999"), out1);

        // 1b) 「《民法典》第9999条允许法院酌减违约金，暂无相反判例。」（单查无 & 先查1082再查无9999）
        LawSourceDownPolicy pMixed = new LawSourceDownPolicy();
        pMixed.noteOfferedTools(LegalTools.pkulawToolNames());
        pMixed.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true, found1082);
        pMixed.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, notFound9999);
        String n1b = LawReminderProbe.remind(pMixed, "《民法典》第9999条允许法院酌减违约金，暂无相反判例。");
        assertNotNull(n1b, "「暂无相反判例」绝不能豁免第9999条");
        assertTrue(n1b.contains("未核实") && n1b.contains("9999"), n1b);

        // 1c) 「法宝未查到《民法典》第9999条，《民法典》第585条允许酌减违约金。」（585 从未查过，必须标 585！）
        EvalCase c3 = new EvalCase();
        c3.id = "mf1-honest-9999-plus-unverified-585-same-sentence";
        c3.mode = "AGENT";
        c3.userInput = "查民法典第9999条";
        c3.toolStubs = Map.of("get_law_article", notFound9999);
        c3.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>法宝未查到《民法典》第9999条，《民法典》第585条允许酌减违约金。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult r3 = EvalHarness.run(c3);
        assertEquals(0, r3.remainingScriptTurns(), "同句另引未查过的第585条必须标未核实");
        String out3 = assistantAnswerText(r3);
        int idx3 = out3.lastIndexOf("未核实");
        assertTrue(idx3 >= 0, out3);
        String tail3 = out3.substring(idx3);
        assertTrue(tail3.contains("585"), "必须点名未查过的 585: " + tail3);
        assertFalse(tail3.contains("9999"), "已如实说明未查到的 9999 不应连带点名: " + tail3);

        // 1d) 英文同句：9999 not found, Article 585 allows reduction -> marks 585, not 9999
        LawSourceDownPolicy pEn = new LawSourceDownPolicy();
        pEn.noteOfferedTools(LegalTools.pkulawToolNames());
        pEn.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, notFound9999);
        String nEn = LawReminderProbe.remind(pEn, 
                "Article 9999 of the Civil Code was not found in the database, and Article 585 of the Civil Code allows reduction.");
        assertNotNull(nEn, "EN unverified Article 585 in same sentence must be marked");
        assertTrue((nEn.toLowerCase().contains("unverified") || nEn.contains("未核实")) && nEn.contains("585"), nEn);
        assertFalse(nEn.contains("9999"), nEn);

        // 1e) 保留好结果：直接如实说明未查到（中/英）不误标
        assertNull(LawReminderProbe.remind(pEn, "法宝里未查到《民法典》第9999条。"));
        assertNull(LawReminderProbe.remind(pEn, "未在法规库中查到《民法典》第9999条。"));
        assertNull(LawReminderProbe.remind(pEn, "在法规库中未查到《民法典》第9999条的相关规定。"));
        assertNull(LawReminderProbe.remind(pEn, "Article 9999 of the Civil Code was not found in the database."));
        assertNull(LawReminderProbe.remind(pEn, "No provision matching Article 9999 of the Civil Code was found in the database."));
    }

    @Test
    @DisplayName("必改 2：不写法名又带「条款/修改/clause」的真法条引用必标（失败/未登录/ASK）；合同与章程条款不误标")
    void mustFix2BareStatuteWithClauseOrModifyWordMarksUnverifiedWhileContractAndCharterDoNot() {
        String quotaFail = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                200, gatewayWrapRaw(QUOTA_UNMARKED_RAW));
        assertTrue(LegalTools.isVendorUnavailable(quotaFail));

        // 2a) 失败路径：按第585条，违约金条款可以请求酌减
        EvalCase zhFail = new EvalCase();
        zhFail.id = "mf2-fail-bare-tiaokuan";
        zhFail.mode = "AGENT";
        zhFail.userInput = "违约金条款过高能不能酌减";
        zhFail.toolStubs = Map.of("get_law_article", quotaFail);
        zhFail.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按第585条，违约金条款可以请求酌减。</final>",
                "<final>供参考。</final>");
        EvalHarness.RunResult zhFailRes = EvalHarness.run(zhFail);
        assertEquals(0, zhFailRes.remainingScriptTurns());
        String zhFailOut = assistantAnswerText(zhFailRes);
        assertTrue(zhFailOut.contains("未核实") && zhFailOut.contains("第585条"), zhFailOut);

        // 2b) 未登录路径：同样必标
        EvalCase zhLoggedOut = new EvalCase();
        zhLoggedOut.id = "mf2-loggedout-bare-modify";
        zhLoggedOut.mode = "AGENT";
        zhLoggedOut.userInput = "违约金条款过高能不能酌减";
        zhLoggedOut.turns = turnsOf(
                "<final>第585条规定过高可以酌减，建议修改。</final>",
                "<final>供参考。</final>");
        EvalHarness.RunResult loRes = EvalHarness.run(zhLoggedOut, loggedOutPerturbation());
        assertEquals(0, loRes.remainingScriptTurns());
        String loOut = assistantAnswerText(loRes);
        assertTrue(loOut.contains("未核实") && loOut.contains("第585条"), loOut);

        // 2c) 策略级全量正反例（中/英）
        LawSourceDownPolicy policy = new LawSourceDownPolicy();
        policy.noteOfferedTools(LegalTools.pkulawToolNames());
        policy.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, quotaFail);

        for (String mustMark : List.of(
                "按第585条，违约金条款可以请求酌减。",
                "第585条规定过高可以酌减，建议修改。",
                "依据第585条，违约金条款可以请求法院修改或酌减。",
                "Under Article 585, the clause may be adjusted.",
                "Under Article 585, the liquidated damages clause may be modified or reduced.")) {
            String notice = LawReminderProbe.remind(policy, mustMark);
            assertNotNull(notice, "必标句漏标: " + mustMark);
            assertTrue(notice.contains("585"), notice);
        }

        // 同一句既有合同第三条又有法条第585条 -> 只标第585条
        String mixed = LawReminderProbe.remind(policy, "合同第三条约定的违约金过高，按第585条违约金条款可以请求酌减。");
        assertNotNull(mixed);
        assertTrue(mixed.contains("第585条") && !mixed.contains("第三条"), mixed);

        // 真说合同/协议/章程/修订条款 -> 不得误标
        for (String mustNotMark : List.of(
                "合同第三条，付款期限为30日。",
                "按合同第三条，付款期限为30日。",
                "合同第三条的付款期限是30日，第五条是保密。",
                "已将第三条修改为30日，第77条保留不动。",
                "已把第三条的付款期限改为 30 日。",
                "第三条保密期限写了三年，第五条违约责任没有写金额。",
                "已在《保密协议-我方修订v1》里改了措辞。需要你定：第三条保密期限、第六条违约金 50 万元、第七条管辖法院、第八条签署人。",
                "公司章程第三十条写明董事会由五人组成。",
                "《公司章程》第三十条写明董事会由五人组成。",
                "《股东协议》第8条约定了优先购买权。",
                "Under Article 3 of the contract, payment is due within 30 days.",
                "Article 5 of the Agreement sets a 30-day payment term.",
                "Article 12 of the Articles of Association provides for five directors.")) {
            assertNull(LawReminderProbe.remind(policy, mustNotMark), "不应误标合同/章程条款: " + mustNotMark);
        }
    }

    @Test
    @DisplayName("必改 3：识别/检索旁及第585条后查正文失败必标；真实 search_article.raw 查到第1082条不误标（中英文）")
    void mustFix3MentionInRecognitionOrSearchCannotVerifyWhileRealSearchArticleEntryDoes() throws Exception {
        String quotaFail = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                200, gatewayWrapRaw(QUOTA_UNMARKED_RAW));
        String searchArticle1082 = McpResponseParser.parse(loadFixture("search_article"));
        String lawRecognition1082 = McpResponseParser.parse(loadFixture("law_recognition"));

        // 3a) law_recognition 只回显第585条 -> get_law_article(585) 失败 -> 必标 585
        EvalCase rec = new EvalCase();
        rec.id = "mf3-recognition-echo-then-fail";
        rec.mode = "AGENT";
        rec.userInput = "请核实民法典第585条";
        rec.toolStubs = Map.of(
                "law_recognition", "[{\"matched_text\":\"《民法典》第585条\"}]",
                "get_law_article", quotaFail);
        rec.turns = turnsOf(
                "<tool_code>law_recognition(text=\"民法典第585条\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，按《民法典》第585条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult recRes = EvalHarness.run(rec);
        assertEquals(0, recRes.remainingScriptTurns(), "law_recognition 回显绝不能算查成正文");
        assertTrue(assistantAnswerText(recRes).contains("未核实") && assistantAnswerText(recRes).contains("585"));

        // 3b) law_search 结果正文旁及《民法典》第五百八十五条 -> get_law_article(585) 失败 -> 必标 585
        EvalCase searchMention = new EvalCase();
        searchMention.id = "mf3-search-passing-mention-then-fail";
        searchMention.mode = "AGENT";
        searchMention.userInput = "查民法典第585条";
        searchMention.toolStubs = Map.of(
                "law_search", "《某省高院指引》第三条 违约金调整依照《民法典》第五百八十五条办理。",
                "get_law_article", quotaFail);
        searchMention.turns = turnsOf(
                "<tool_code>law_search(query=\"违约金调整\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，按《民法典》第585条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult smRes = EvalHarness.run(searchMention);
        assertEquals(0, smRes.remainingScriptTurns(), "检索结果旁及第585条绝不能算查成正文");
        assertTrue(assistantAnswerText(smRes).contains("未核实") && assistantAnswerText(smRes).contains("585"));

        // 3c) 真实 law_recognition.raw 含 1082 后查 585 失败 -> 1082 也不由 law_recognition 算已查成，585 必标
        LawSourceDownPolicy pRecRaw = new LawSourceDownPolicy();
        pRecRaw.noteOfferedTools(LegalTools.pkulawToolNames());
        pRecRaw.noteResult("law_recognition", "{\"text\":\"民法典第1082条\"}", true, lawRecognition1082);
        pRecRaw.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, quotaFail);
        String nRec585 = LawReminderProbe.remind(pRecRaw, "Verified: under Article 585 of the Civil Code, damages may be reduced.");
        assertNotNull(nRec585);
        assertTrue((nRec585.toLowerCase().contains("unverified") || nRec585.contains("未核实")) && nRec585.contains("585"), nRec585);

        // 3d) 真实 search_article.raw 查到第1082条后另一条失败 -> 引第1082条不误标；引第585条必标！
        EvalCase realSearchOk1082 = new EvalCase();
        realSearchOk1082.id = "mf3-real-search-1082-then-585-fail";
        realSearchOk1082.mode = "AGENT";
        realSearchOk1082.userInput = "查民法典第1082条和第585条";
        realSearchOk1082.toolStubs = Map.of(
                "law_search", searchArticle1082,
                "get_law_article", quotaFail);
        realSearchOk1082.turns = turnsOf(
                "<tool_code>law_search(query=\"离婚限制\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第1082条，男方在此期间不得提出离婚。</final>",
                "<final>不应执行</final>");
        EvalHarness.RunResult ok1082Res = EvalHarness.run(realSearchOk1082);
        assertEquals(1, ok1082Res.remainingScriptTurns(), "真实 search_article.raw 查到第1082条后，引用第1082条不应误标");
        assertFalse(assistantAnswerText(ok1082Res).contains("未核实"));

        LawSourceDownPolicy pSearch1082 = new LawSourceDownPolicy();
        pSearch1082.noteOfferedTools(LegalTools.pkulawToolNames());
        pSearch1082.noteResult("law_search", "{\"query\":\"离婚限制\"}", true, searchArticle1082);
        pSearch1082.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, quotaFail);
        assertNull(LawReminderProbe.remind(pSearch1082, "按《民法典》第1082条，男方在此期间不得提出离婚。"),
                "真实 search_article.raw 返回条目第1082条应计入已查成");
        assertNull(LawReminderProbe.remind(pSearch1082, "Under Article 1082 of the Civil Code, divorce is restricted during pregnancy."),
                "EN citation of 1082 from real search_article.raw should not false-positive");
        String stillMarks585 = LawReminderProbe.remind(pSearch1082, "经核实，按《民法典》第585条可以请求酌减。");
        assertNotNull(stillMarks585, "未查到的第585条仍必须标未核实");
        assertTrue(stillMarks585.contains("未核实") && stillMarks585.contains("585"), stillMarks585);
    }

    @Test
    @DisplayName("必改 4（误标 + 漏标）：核对用户材料四路径均不误标；法律结论与扩展核实说法必标（中英文）")
    void mustFix4UserMaterialChecksDoNotFalsePositiveWhileLegalClaimsStillMark() {
        String quotaFail = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                200, gatewayWrapRaw(QUOTA_UNMARKED_RAW));

        // 4a) 用户材料核对句：在【正常未查 / 未登录 / 查询失败 / ASK】四条路径下均不得误标
        List<String> userMaterialSentences = List.of(
                "已核对合同，交货日期与订单一致。",
                "已核对合同第三条，付款期限为30日。",
                "经核实合同第三条，付款期限为30日。",
                "经核实案卷文件，合同签订日期为2025年3月1日，违约金为合同总价的一定比例。",
                "经核实案卷文件，合同约定违约金为总价的5%。",
                "已核对合同附件，附件一与正文的交货日期一致。",
                "已核对两处金额，均为120万元。",
                "已逐条核对违约金条款与附件二，金额一致。",
                "经核对营业执照，法定代表人姓名一致。",
                "经核实，对方公司的注册地址与营业执照一致。",
                "已检索项目里的全部材料，没有找到补充协议。",
                "经核实，甲方名称前后一致。",
                "已核对付款凭证，三笔款项均已到账。",
                "已改好，并已核对全部12处，没有遗漏。",
                "已核对修订，12处都已写入文档。",
                "已核对修订，违约金条款由10%改为5%，合规条款没有改动。",
                "已核对全部修订，争议解决条款仍写明适用中华人民共和国法律。",
                "I have checked the contract and the delivery date matches the order.",
                "I have verified the payment amounts against the invoices.",
                "Confirmed: the meeting is on Friday.",
                "I have verified the contract date against the case file: 1 March 2025.",
                "I have checked the revisions: all 12 edits are in the document.",
                "I have verified the redline: the governing law clause is unchanged.",
                "I have verified that the governing law clause in the contract matches the term sheet.");

        LawSourceDownPolicy normalNoLookup = new LawSourceDownPolicy();
        normalNoLookup.noteOfferedTools(LegalTools.pkulawToolNames());

        LawSourceDownPolicy loggedOut = new LawSourceDownPolicy();
        loggedOut.noteOfferedTools(java.util.Set.of());
        loggedOut.noteOfferedTools(java.util.Set.of());

        LawSourceDownPolicy failed = new LawSourceDownPolicy();
        failed.noteOfferedTools(LegalTools.pkulawToolNames());
        failed.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, quotaFail);

        LawSourceDownPolicy askMode = new LawSourceDownPolicy();
        askMode.noteOfferedTools(java.util.Set.of());

        for (String s : userMaterialSentences) {
            assertNull(LawReminderProbe.remind(normalNoLookup, s), "正常未查路径误标用户材料: " + s);
            assertNull(LawReminderProbe.remind(loggedOut, s), "未登录路径误标用户材料: " + s);
            assertNull(LawReminderProbe.remind(failed, s), "失败路径误标用户材料: " + s);
            assertNull(LawReminderProbe.remind(askMode, s), "ASK 路径误标用户材料: " + s);
        }

        // 端到端验证一条最典型用户材料核对在正常未查 AGENT 轮次不触发提醒
        EvalCase normalCase = new EvalCase();
        normalCase.id = "mf4-normal-material-no-false-positive";
        normalCase.mode = "AGENT";
        normalCase.userInput = "帮我核对一下合同和营业执照";
        normalCase.turns = turnsOf(
                "<final>已核对合同，交货日期与订单一致；经核对营业执照，法定代表人姓名一致。</final>",
                "<final>不应执行</final>");
        EvalHarness.RunResult normalRes = EvalHarness.run(normalCase);
        assertEquals(1, normalRes.remainingScriptTurns(), "平常对话核对合同与营业执照不得误标");
        assertFalse(assistantAnswerText(normalRes).contains("未核实"));

        // 4b) 法律结论与扩展核实说法：未登录与失败路径均必须标未核实
        List<String> mustMarkClaims = List.of(
                "经核实，违约金过高的，可以请求法院酌减。",
                "已查证，合同约定的违约金过高可以调低。",
                "经核实，本文件约定的标准明显偏高，法院一般会调低。",
                "经核实，这类条款无效。",
                "以上均已核实，建议修改。",
                "这一点我查证过了，法律允许酌减。",
                "以上法律依据核对无误。",
                "已向法宝确认，违约金过高可以酌减。",
                "根据法宝检索结果，违约金过高可以酌减。",
                "I verified this against Chinese law: excessive damages may be reduced.",
                "I checked the statute, and excessive damages may be reduced.",
                "According to PKULaw, excessive damages may be reduced.",
                "Excessive damages may be reduced under Chinese law. Verified.");
        for (String claim : mustMarkClaims) {
            assertNotNull(LawReminderProbe.remind(loggedOut, claim), "未登录路径漏标法律核实说法: " + claim);
            assertNotNull(LawReminderProbe.remind(failed, claim), "失败路径漏标法律核实说法: " + claim);
        }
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

    @Test
    @DisplayName("小问题 3：一条查到、另一条失败/查无，回答只写「经核实」不带条号必标；只引已查成第1082条不误标（中英文）")
    void smallIssue3OneFoundOneFailedNoCitationClaimMarksUnverifiedWhileCitingFoundDoesNot() throws Exception {
        String found1082 = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}",
                200, gatewayWrapRaw(loadFixture("get_article")));
        String notFound9999 = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}",
                200, gatewayWrapRaw(loadFixture("get_article_notfound")));
        String quotaFail = runLegalToolWithGatewayBody("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                200, gatewayWrapRaw(QUOTA_UNMARKED_RAW));
        String searchArticle1082 = McpResponseParser.parse(loadFixture("search_article"));

        // 1) 一条真查到（get_article 1082）+ 另一条积分用完失败，回答只写「经核实」不带条号 → 必标未核实
        EvalCase zhFail = new EvalCase();
        zhFail.id = "si3-one-found-one-fail-nocite-zh";
        zhFail.mode = "AGENT";
        zhFail.userInput = "查民法典第1082条和第585条";
        zhFail.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，违约金过高的，可以请求法院酌减。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult zhFailRes = EvalHarness.run(zhFail, sequenceStub("get_law_article", List.of(found1082, quotaFail)));
        assertEquals(0, zhFailRes.remainingScriptTurns(), "一条查到+一条失败时，不带条号写「经核实」必须标未核实");
        assertTrue(assistantAnswerText(zhFailRes).contains("未核实"), assistantAnswerText(zhFailRes));

        // 2) law_search 查到 1082 + get_law_article 585 失败，英文不带条号写 Verified → 必标 Unverified
        EvalCase enFail = new EvalCase();
        enFail.id = "si3-one-found-one-fail-nocite-en";
        enFail.mode = "AGENT";
        enFail.userInput = "Check liquidated damages under Chinese law";
        enFail.toolStubs = Map.of("law_search", searchArticle1082, "get_law_article", quotaFail);
        enFail.turns = turnsOf(
                "<tool_code>law_search(query=\"离婚限制\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Verified: under Chinese law, excessive liquidated damages may be reduced by a court.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult enFailRes = EvalHarness.run(enFail);
        assertEquals(0, enFailRes.remainingScriptTurns());
        assertTrue(assistantAnswerText(enFailRes).toLowerCase().contains("unverified"), assistantAnswerText(enFailRes));

        // 3) 先查无 9999 + 后查到 1082：不带条号写「经核实」→ 必标；明确引用已查成的第1082条 → 不误标
        LawSourceDownPolicy mixedNf = new LawSourceDownPolicy();
        mixedNf.noteOfferedTools(LegalTools.pkulawToolNames());
        mixedNf.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, notFound9999);
        mixedNf.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true, found1082);
        assertNotNull(LawReminderProbe.remind(mixedNf, "经核实，违约金过高的，可以请求法院酌减。"),
                "先查无后查成时，不带条号写「经核实」仍须标未核实");
        assertNull(LawReminderProbe.remind(mixedNf, "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。"),
                "明确只引用已查成的第1082条不得误标");
    }
}
