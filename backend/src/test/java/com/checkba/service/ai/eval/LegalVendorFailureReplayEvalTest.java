// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.PkulawChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回放「民法典第1082条」事故：法宝上游对 get_article 回 "Unknown tool"。
 * 接入 Harness（用空扰动器触发接线），断言：不展开 [mcp]、不出 ask_user 护栏、
 * 模型拿到的是「法源暂时不可用」说明，且其余法宝工具本轮不再下发。
 */
@DisplayName("法宝上游失败回放（Unknown tool）")
class LegalVendorFailureReplayEvalTest {

    @Test
    void vendorUnknownToolDoesNotTriggerMcpExpansionOrAskUserGuard() {
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(any(), any(), any()))
                .thenReturn("Error from MCP server: Unknown tool: get_article");
        // 真实 LegalTools 的输出作为桩：验的是「上游错误 → 模型所见文本」这一整条
        String vendorOutput = new LegalTools(null, channel, null)
                .get_law_article("中华人民共和国民法典", "1082");

        EvalCase c = new EvalCase();
        c.id = "legal-vendor-unknown-tool";
        c.title = "get_article 上游 Unknown tool：给明确说明，不误触发 [mcp] 展开与 ask_user 护栏";
        c.mode = "AGENT";
        c.userInput = "民法典第1082条是什么";
        c.toolStubs = Map.of("get_law_article", vendorOutput);

        EvalCase.Turn t1 = new EvalCase.Turn();
        t1.text = "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>";
        EvalCase.Turn t2 = new EvalCase.Turn();
        t2.text = "<final>法宝暂时不可用，以下仅供线索（非权威来源，待核实）。</final>";
        c.turns = List.of(t1, t2);

        EvalHarness.RunResult r = EvalHarness.run(c, new EnvPerturbation() {
            @Override
            public Dimension dimension() {
                return Dimension.RULE;
            }

            @Override
            public String description() {
                return "wire harness only";
            }
        });

        assertEquals(0, r.remainingScriptTurns());
        assertTrue(r.errorEvents().isEmpty(), "" + r.errorEvents());
        assertEquals(List.of("get_law_article"),
                r.dispatches().stream().map(RecordingToolRegistry.Dispatch::resolvedName).toList());
        for (EvalHarness.SseEvent e : r.events("harness_adaptation")) {
            assertFalse(e.data().contains("EXPAND_TOOL_CATEGORY"), "不应展开类目：" + e.data());
            assertFalse(e.data().contains("CLARIFY_WITH_USER"), "不应出现 ask_user 护栏：" + e.data());
        }
        assertTrue(r.promptTexts().stream().noneMatch(p -> p.contains("展开工具类目 [mcp]")), "不应有 [mcp] 展开文案");
        assertTrue(r.promptTexts().stream().noneMatch(p -> p.contains("Harness 领域护栏")), "不应有护栏文案");
        assertTrue(r.promptTexts().stream().anyMatch(p -> p.contains("北大法宝法源暂时不可用")),
                "模型应收到法源不可用说明");
        // 其余法宝工具本轮下线
        List<String> round2 = r.toolNamesOfferedPerLlmCall().get(1);
        assertFalse(round2.contains("law_search"), round2.toString());
        assertFalse(round2.contains("get_law_article"), round2.toString());
    }

    /** gap P8：法源不可用后替代查询用满 2 次，网页工具下一轮起不再下发；之前确实下发过（防空断言）。 */
    @Test
    void webLookupToolsAreWithdrawnOnceTheSourceDownBudgetIsSpent() {
        EvalCase c = new EvalCase();
        c.id = "legal-source-down-withdraws-web";
        c.title = "法宝不可用后 2 次替代查询用满即下线 search_web / browse_url";
        c.mode = "AGENT";
        c.userInput = "民法典第1082条是什么";
        c.toolStubs = Map.of(
                "get_law_article", "Error: " + LegalTools.VENDOR_UNAVAILABLE_MARKER + " 北大法宝法源暂时不可用",
                "search_web", "[{\"title\":\"x\",\"url\":\"https://example.com/a\"}]",
                "browse_url", "网页正文");
        EvalCase.Turn t1 = new EvalCase.Turn();
        t1.text = "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>";
        EvalCase.Turn t2 = new EvalCase.Turn();
        t2.text = "<tool_code>search_web(query=\"民法典第1082条\")</tool_code>";
        EvalCase.Turn t3 = new EvalCase.Turn();
        t3.text = "<tool_code>browse_url(url=\"https://example.com/a\")</tool_code>";
        EvalCase.Turn t4 = new EvalCase.Turn();
        t4.text = "<final>第1082条的内容来自非权威网页，未核实。</final>";
        c.turns = List.of(t1, t2, t3, t4);

        EvalHarness.RunResult r = EvalHarness.run(c);

        assertEquals(0, r.remainingScriptTurns());
        List<List<String>> offered = r.toolNamesOfferedPerLlmCall();
        assertEquals(4, offered.size(), offered.toString());
        assertTrue(offered.get(2).contains("browse_url"), "额度用满前应仍下发：" + offered.get(2));
        assertFalse(offered.get(3).contains("search_web"), offered.get(3).toString());
        assertFalse(offered.get(3).contains("browse_url"), offered.get(3).toString());
    }

    /** PR #2872 追加复核：真实 LegalTools 因未登录整组隐藏法宝工具时，一次查询都没发生，凭记忆引用法条也必须标未核实并说明未登录（中英文）。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false", "true"})
    void hiddenPkulawToolsWhenNotSignedInFlagMemoryStatuteCitationEndToEnd(boolean english) {
        EvalCase c = new EvalCase();
        c.id = "legal-hidden-not-signed-in-" + (english ? "en" : "zh");
        c.title = "未登录时法宝工具整组隐藏，回答凭记忆引用法条须标未核实并说明原因";
        c.mode = "AGENT";
        c.userInput = english ? "Can liquidated damages be reduced under Chinese law?" : "违约金约定过高能不能调低";
        EvalCase.Turn t1 = new EvalCase.Turn();
        t1.text = english
                ? "<final>Verified: under Article 585 of the Civil Code, excessive liquidated damages can be reduced.</final>"
                : "<final>经核实，按《民法典》第585条，违约金过高可以请求法院酌减。</final>";
        EvalCase.Turn t2 = new EvalCase.Turn();
        t2.text = english
                ? "<final>Keeping my previous response unchanged.</final>"
                : "<final>维持上述回答不变。</final>";
        c.turns = List.of(t1, t2);

        EvalHarness.RunResult r = EvalHarness.run(c, new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.SETUP; }
            @Override public String description() { return "user not signed in: PKULaw tools hidden via ExternalServiceAvailability"; }
            @Override public void beforeRun(EvalCase ignored, RecordingToolRegistry registry) {
                Object bean = registry.resolve("get_law_article").orElseThrow().bean();
                org.springframework.test.util.ReflectionTestUtils.setField(bean, "externalServiceAvailability",
                        mock(com.checkba.service.platform.ExternalServiceAvailability.class));
            }
        });

        assertEquals(0, r.remainingScriptTurns(), "应触发一次补标轮");
        assertTrue(r.dispatches().isEmpty(), "未登录隐藏法宝工具时不应发生法宝调用：" + r.dispatches());
        assertFalse(r.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"), "首轮不应下发 get_law_article");
        assertFalse(r.toolNamesOfferedPerLlmCall().get(0).contains("law_search"), "首轮不应下发 law_search");
        String streamed = r.lastAssistantMessage().orElse("");
        if (english) {
            assertTrue(streamed.toLowerCase(java.util.Locale.ROOT).contains("unverified"), streamed);
            assertTrue(streamed.toLowerCase(java.util.Locale.ROOT).contains("not signed in"), streamed);
        } else {
            assertTrue(streamed.contains("未核实"), streamed);
            assertTrue(streamed.contains("未登录"), streamed);
        }
    }

    private static EvalHarness.RunResult replay(String id, String question, List<String> turns, EnvPerturbation env) {
        EvalCase c = new EvalCase();
        c.id = id;
        c.mode = "AGENT";
        c.userInput = question;
        c.turns = turns.stream().map(text -> {
            EvalCase.Turn turn = new EvalCase.Turn();
            turn.text = text;
            return turn;
        }).toList();
        return EvalHarness.run(c, env);
    }

    /** get_law_article 按条号给结果：第1082条查到（录好的原文），第585条按 second。 */
    private static EnvPerturbation articleResults(String second) throws Exception {
        String raw = java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw"));
        String found1082 = cn.hutool.json.JSONUtil.parseObj(raw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        return new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.RULE; }
            @Override public String description() { return "article 1082 found, article 585 as given"; }
            @Override public String interceptTool(String resolvedName, String argsJson, com.checkba.service.ai.tools.ToolContext ctx,
                                                  List<RecordingToolRegistry.Dispatch> history, Map<String, String> stubs) {
                if (!"get_law_article".equals(resolvedName)) return null;
                return argsJson.contains("1082") ? found1082 : second;
            }
        };
    }

    /** dev-board#3050：一条查到、另一条积分用完，回答不带条号写「经核实」，要补标一轮；模型不补时正文里仍有「未核实」。两条都查到的不标。 */
    @Test
    void claimWithoutArticleIsMarkedWhenOnlyOneOfTwoLookupsSucceeded() throws Exception {
        String lookup1082 = "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"1082\")</tool_code>";
        String lookup585 = "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>";
        String quota = "Error: " + LegalTools.VENDOR_UNAVAILABLE_MARKER + " 北大法宝积分不足";

        EvalHarness.RunResult zh = replay("legal-one-of-two-zh", "查民法典第1082条和第585条", List.of(lookup1082, lookup585,
                "<final>经核实，违约金过高的，可以请求法院酌减。</final>", "<final>以上供参考。</final>"), articleResults(quota));
        assertEquals(0, zh.remainingScriptTurns(), "应触发一次补标轮");
        assertTrue(zh.lastAssistantMessage().orElse("").contains("未核实"), zh.lastAssistantMessage().orElse(""));

        EvalHarness.RunResult en = replay("legal-one-of-two-en", "Check liquidated damages under Chinese law", List.of(lookup1082, lookup585,
                "<final>Verified: under Chinese law, excessive liquidated damages may be reduced by a court.</final>",
                "<final>Hope this helps.</final>"), articleResults(quota));
        assertEquals(0, en.remainingScriptTurns(), "应触发一次补标轮");
        assertTrue(en.lastAssistantMessage().orElse("").contains("Unverified"), en.lastAssistantMessage().orElse(""));

        String found585 = "《中华人民共和国民法典》第五百八十五条 约定的违约金过分高于造成的损失的，人民法院可以根据当事人的请求予以适当减少。";
        for (String ok : List.of("经核实，违约金过高的，可以请求法院酌减。",
                "经核实，按《民法典》第585条，违约金过高的，可以请求法院酌减。",
                "Verified: under Chinese law, excessive liquidated damages may be reduced by a court.")) {
            EvalHarness.RunResult both = replay("legal-two-of-two", "查民法典第1082条和第585条", List.of(lookup1082, lookup585,
                    "<final>" + ok + "</final>", "<final>不应执行</final>"), articleResults(found585));
            assertEquals(1, both.remainingScriptTurns(), "两条都查到时不应再要求补标：" + ok);
            String answer = both.lastAssistantMessage().orElse("");
            assertFalse(answer.contains("未核实") || answer.toLowerCase(java.util.Locale.ROOT).contains("unverified"), answer);
        }
    }

    /** dev-board#3050：没登录时说「口头约定也具有法律约束力」，不带条号，也要标未核实并说明未登录。 */
    @Test
    void claimAboutOralAgreementsIsMarkedWhenNotSignedIn() {
        EnvPerturbation notSignedIn = new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.SETUP; }
            @Override public String description() { return "user not signed in"; }
            @Override public void beforeRun(EvalCase ignored, RecordingToolRegistry registry) {
                org.springframework.test.util.ReflectionTestUtils.setField(
                        registry.resolve("get_law_article").orElseThrow().bean(), "externalServiceAvailability",
                        mock(com.checkba.service.platform.ExternalServiceAvailability.class));
            }
        };
        EvalHarness.RunResult zh = replay("legal-oral-agreement-zh", "口头约定算不算数", List.of(
                "<final>经查询，一般情形下口头约定也具有法律约束力。</final>", "<final>以上供参考。</final>"), notSignedIn);
        assertEquals(0, zh.remainingScriptTurns(), "应触发一次补标轮");
        String zhAnswer = zh.lastAssistantMessage().orElse("");
        assertTrue(zhAnswer.contains("未核实") && zhAnswer.contains("未登录"), zhAnswer);

        EvalHarness.RunResult en = replay("legal-oral-agreement-en", "Is an oral agreement enforceable?", List.of(
                "<final>We have confirmed after checking that oral agreements are generally enforceable.</final>",
                "<final>Hope this helps.</final>"), notSignedIn);
        assertEquals(0, en.remainingScriptTurns(), "应触发一次补标轮");
        String enAnswer = en.lastAssistantMessage().orElse("");
        assertTrue(enAnswer.contains("Unverified") && enAnswer.contains("not signed in"), enAnswer);
    }
}
