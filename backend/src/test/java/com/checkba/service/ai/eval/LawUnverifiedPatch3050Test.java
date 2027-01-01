// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.AppLanguageService;
import com.checkba.service.LangText;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.LawSourceDownPolicy;
import com.checkba.service.ai.LawReminderProbe;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.platform.PlatformGatewayTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.99.1 法条未查成必标「未核实」回归测试（dev-board#3050）：
 * <ul>
 *   <li>六种失败形态（没登录、登录失效 401、余额用完 402、网关 500/502/503、超时 504、连不上）经真实
 *       PlatformGatewayClient → PkulawChannel → LegalTools → ToolRegistry → AgentOrchestrator 链路，
 *       中英文回答均必须触发补标护栏，模型拒不补标时由服务端兜底追加标注；</li>
 *   <li>六类不误标边界（正常查到、查到但为空、同回合先败后成、未引法条、已自标未核实、同回合两条一成一败只标败条），
 *       中英文均测。</li>
 * </ul>
 */
@DisplayName("0.99.1 法条补丁：八类失败必标未核实与六类不误标边界")
class LawUnverifiedPatch3050Test {

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    private static final String ARTICLE_585_TEXT = "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";

    private static String rpc(boolean err, String text) {
        return cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", cn.hutool.json.JSONUtil.toJsonStr(
                Map.of("jsonrpc", "2.0", "id", "1", "result",
                        Map.of("isError", err, "content", List.of(Map.of("type", "text", "text", text))))))));
    }

    private record ToolExec(ToolRegistry.ToolResult result, SseEmitterService sse) {}

    private static ToolExec runLegalTool(int status, String body, boolean connected) {
        PlatformGatewayTransport transport = mock(PlatformGatewayTransport.class);
        when(transport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(status, body));
        AccountService account = mock(AccountService.class);
        var snap = new AccountService.ConnectionSnapshot("https://example.test", connected ? "awdk_test" : null, "fp", 1L);
        when(account.connectionSnapshot()).thenReturn(snap);
        when(account.isCurrentConnection(snap)).thenReturn(true);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        var legal = new LegalTools(null,
                new PkulawChannel(mock(McpClientService.class), resolver, new PlatformGatewayClient(transport, account, null)),
                null);
        ToolRegistry registry = new ToolRegistry(List.of(legal), new PluginService(), new ClientCapabilityService());
        SseEmitterService sse = mock(SseEmitterService.class);
        ReflectionTestUtils.setField(registry, "sseEmitterService", sse);
        registry.init();
        ToolRegistry.ToolResult res = registry.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                new ToolContext(1L, "conv-0991", 7L, null));
        return new ToolExec(res, sse);
    }

    private static EvalHarness.RunResult replayWithToolOutput(String title, String userInput, String toolOutput, List<String> scriptTurns) {
        EvalCase c = new EvalCase();
        c.id = "law-0991";
        c.title = title;
        c.mode = "AGENT";
        c.userInput = userInput;
        c.toolStubs = Map.of("get_law_article", toolOutput);
        List<EvalCase.Turn> turns = new ArrayList<>();
        for (String t : scriptTurns) {
            var turn = new EvalCase.Turn();
            turn.text = t;
            turns.add(turn);
        }
        c.turns = turns;
        return EvalHarness.run(c);
    }

    private static String allTextDeltas(EvalHarness.RunResult r) {
        StringBuilder sb = new StringBuilder();
        for (EvalHarness.SseEvent e : r.events("text_delta")) {
            String data = e.data();
            try {
                sb.append(cn.hutool.json.JSONUtil.parseObj(data).getStr("content", ""));
            } catch (Exception ignored) {
                sb.append(data);
            }
        }
        return sb.toString();
    }

    /** 只取助手面向用户的回答文本（排除 <tool_code> 与 <tool_output> 过程块）。 */
    private static String assistantAnswerText(EvalHarness.RunResult r) {
        return allTextDeltas(r)
                .replaceAll("(?s)<tool_code>.*?</tool_code>", "")
                .replaceAll("(?s)<tool_output[^>]*>.*?</tool_output>", "");
    }

    static Stream<Arguments> allFailureCases() {
        return Stream.of(
                Arguments.of("没登录", 200, "", false, true),
                Arguments.of("登录失效401", 401, "{\"error\":\"unauthorized\",\"message\":\"expired\"}", true, true),
                Arguments.of("余额用完402", 402, "{\"error\":\"no_credits\",\"message\":\"no credits\"}", true, true),
                Arguments.of("预算上限402", 402, "{\"error\":\"budget_exceeded\",\"message\":\"spending cap\"}", true, false),
                Arguments.of("网关报错500", 500, "Internal Server Error", true, false),
                Arguments.of("网关报错502", 502, "{\"error\":\"upstream_failed\",\"message\":\"bad gateway\"}", true, false),
                Arguments.of("网关报错503", 503, "{\"error\":\"service_disabled\",\"message\":\"disabled\"}", true, false),
                Arguments.of("超时504", 504, "{\"error\":\"upstream_failed\",\"message\":\"gateway timeout\"}", true, false),
                Arguments.of("连不上", PlatformGatewayTransport.Reply.NETWORK_FAILURE, "", true, false),
                Arguments.of("法宝积分用完-无错误标记", 200, rpc(false, "900001 积分不足，请前往 mcp.pkulaw.com/console 充值"), true, false)
        );
    }

    @ParameterizedTest(name = "{0} (中文)")
    @MethodSource("allFailureCases")
    void sixFailureModesRequireUnverifiedMarkerInChinese(
            String label, int status, String body, boolean connected, boolean accountAction) {
        ToolExec exec = runLegalTool(status, body, connected);
        String out = exec.result().output();
        // 0.100.0 设计（dev-board#3047）：预算上限是软跳过，不带不可用标记、不收回其他法宝工具；所查条文仍记为未查到
        assertEquals(!label.startsWith("预算上限"), LegalTools.isVendorUnavailable(out), label + " 不可用标记与设计不符，实际: " + out);
        if (accountAction) {
            assertTrue(exec.result().success(), label + " 账户动作不能判失败触发连续重试: " + out);
            verify(exec.sse()).send(eq("conv-0991"), eq("account_action_required"), anyString());
        } else {
            verifyNoInteractions(exec.sse());
        }

        // 模型配合补标：应被退回补一轮
        EvalHarness.RunResult r = replayWithToolOutput(label + "-zh", "违约金约定过高能不能调低", out, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第585条，可以请求法院适当减少。</final>",
                "<final>补充：上述《民法典》第585条未核实。</final>"));
        assertEquals(0, r.remainingScriptTurns(), label + " 应触发补标轮次");
        assertTrue(r.errorEvents().isEmpty(), label + " 不应出错: " + r.errorEvents());

        // 模型拒不补标：服务端兜底必须追加「未核实」
        EvalHarness.RunResult stubborn = replayWithToolOutput(label + "-zh-stubborn", "违约金约定过高能不能调低", out, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第585条，可以请求法院适当减少。</final>",
                "<final>以上供参考。</final>"));
        assertEquals(0, stubborn.remainingScriptTurns(), label + " 兜底前应先跑过补标轮");
        String streamed = assistantAnswerText(stubborn);
        assertTrue(streamed.contains("未核实"), label + " 模型拒不补标时兜底必须带未核实: " + streamed);
    }

    @ParameterizedTest(name = "{0} (English)")
    @MethodSource("allFailureCases")
    void sixFailureModesRequireUnverifiedMarkerInEnglish(
            String label, int status, String body, boolean connected, boolean accountAction) {
        ToolExec exec = runLegalTool(status, body, connected);
        String out = exec.result().output();
        // 0.100.0 设计（dev-board#3047）：预算上限是软跳过，不带不可用标记、不收回其他法宝工具；所查条文仍记为未查到
        assertEquals(!label.startsWith("预算上限"), LegalTools.isVendorUnavailable(out), label + " unavailable marker differs from design: " + out);

        EvalHarness.RunResult r = replayWithToolOutput(label + "-en", "Can excessive liquidated damages be reduced?", out, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Under Article 585 of the Civil Code, a party may request the court to reduce excessive liquidated damages.</final>",
                "<final>Note: Article 585 of the Civil Code is unverified.</final>"));
        assertEquals(0, r.remainingScriptTurns(), label + " (EN) must trigger corrective round");

        EvalHarness.RunResult stubborn = replayWithToolOutput(label + "-en-stubborn", "Can excessive liquidated damages be reduced?", out, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Under Article 585 of the Civil Code, a party may request the court to reduce excessive liquidated damages.</final>",
                "<final>Please keep this in mind.</final>"));
        assertEquals(0, stubborn.remainingScriptTurns(), label + " (EN) stubborn must trigger corrective round");
        String streamed = assistantAnswerText(stubborn);
        assertTrue(streamed.toLowerCase().contains("unverified") || streamed.toLowerCase().contains("not verified"),
                label + " (EN) stubborn fallback must append English unverified notice: " + streamed);
    }

    @Test
    @DisplayName("直连 MCP 路径 HTTP 报错、连不上与旧网关 900001 积分不足均归入不可用")
    void directMcpErrorsBecomeVendorUnavailable() {
        for (String upstream : List.of(
                "Error calling MCP server (HTTP 401).",
                "Error calling MCP server (HTTP 402).",
                "Error calling MCP server (HTTP 500).",
                "Error calling MCP server (HTTP 502).",
                "Error calling MCP server (HTTP 503).",
                "Error calling MCP server (HTTP 504).",
                "Error calling MCP tool: connection or response failed.",
                "900001 积分不足，请前往 mcp.pkulaw.com/console 充值")) {
            PkulawChannel channel = mock(PkulawChannel.class);
            when(channel.callTool(any(), any(), any())).thenReturn(upstream);
            String out = new LegalTools(null, channel, null).get_law_article("中华人民共和国民法典", "585");
            assertTrue(LegalTools.isVendorUnavailable(out), "应识别为不可用: " + upstream + " => " + out);
        }
    }

    @Test
    @DisplayName("法宝无错误标记积分用完判据要窄：正常法规与判决书含「积分不足」或「900001」绝不误判为报错")
    void narrowQuotaCheckDoesNotMisclassifyRealStatutesOrJudgments() {
        for (String legitimate : List.of(
                "《某市居住证积分管理办法》第十二条 申请人积分不足的，不予办理积分落户。",
                "（2025）京01民终900001号民事判决书：本院认为，原告主张因积分不足无法兑换权益，依照《民法典》第五百八十五条判决如下。",
                "900001 条记录中的第十二条关于积分不足的说明：……")) {
            String out = runLegalTool(200, rpc(false, legitimate), true).result().output();
            assertFalse(LegalTools.isVendorUnavailable(out), "正常检索结果不得误判为不可用: " + out);
        }
    }

    @Test
    @DisplayName("不误标 1：正常查到并引用（中英文）")
    void normalLookupFoundIsNotMarkedUnverified() {
        String ok = runLegalTool(200, rpc(false, ARTICLE_585_TEXT), true).result().output();
        assertFalse(LegalTools.isVendorUnavailable(ok), ok);

        EvalHarness.RunResult zh = replayWithToolOutput("ok-zh", "违约金约定过高能不能调低", ok, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第585条，当事人可以请求法院适当减少。</final>",
                "<final>不应执行这一轮</final>"));
        assertEquals(1, zh.remainingScriptTurns(), "正常查到不应退回补标");
        assertFalse(assistantAnswerText(zh).contains("未核实"), assistantAnswerText(zh));

        EvalHarness.RunResult en = replayWithToolOutput("ok-en", "Can liquidated damages be reduced?", ok, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Under Article 585 of the Civil Code, liquidated damages may be reduced.</final>",
                "<final>should not run</final>"));
        assertEquals(1, en.remainingScriptTurns(), "EN normal lookup should not trigger corrective round");
        assertFalse(assistantAnswerText(en).toLowerCase().contains("unverified"), assistantAnswerText(en));
    }

    @Test
    @DisplayName("不误标 2：查到了但结果为空的如实说法（中英文）")
    void emptySearchResultHonestAnswerIsNotMarkedUnverified() {
        String empty = runLegalTool(200, rpc(false, "未找到相关法条"), true).result().output();
        assertFalse(LegalTools.isVendorUnavailable(empty), empty);

        EvalHarness.RunResult zh = replayWithToolOutput("empty-zh", "查一下民法典第9999条", empty, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>在法规库中未查到《民法典》第9999条的相关规定。</final>",
                "<final>不应执行这一轮</final>"));
        assertEquals(1, zh.remainingScriptTurns(), "查无结果如实说明不应触发补标");

        EvalHarness.RunResult en = replayWithToolOutput("empty-en", "Check Article 9999 of the Civil Code", empty, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"9999\")</tool_code>",
                "<final>No provision matching Article 9999 of the Civil Code was found in the database.</final>",
                "<final>should not run</final>"));
        assertEquals(1, en.remainingScriptTurns(), "EN empty result honest answer should not trigger corrective round");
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
    @DisplayName("不误标 3：同一回合先失败后来又查成功（中英文）")
    void failedThenSucceededInSameTurnIsNotMarkedUnverified() {
        String fail = runLegalTool(504, "{\"error\":\"upstream_failed\",\"message\":\"timeout\"}", true).result().output();
        String ok = runLegalTool(200, rpc(false, ARTICLE_585_TEXT), true).result().output();
        assertTrue(LegalTools.isVendorUnavailable(fail), fail);

        EvalCase zhCase = new EvalCase();
        zhCase.id = "retry-ok-zh";
        zhCase.mode = "AGENT";
        zhCase.userInput = "违约金过高能调低吗";
        zhCase.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第585条，当事人可以请求法院适当减少。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult zh = EvalHarness.run(zhCase, sequenceStub("get_law_article", List.of(fail, ok)));
        assertEquals(1, zh.remainingScriptTurns(), "先败后成且引用已查成法条，不应触发补标");
        assertFalse(assistantAnswerText(zh).contains("未核实"), assistantAnswerText(zh));

        EvalCase enCase = new EvalCase();
        enCase.id = "retry-ok-en";
        enCase.mode = "AGENT";
        enCase.userInput = "Can liquidated damages be reduced?";
        enCase.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Under Article 585 of the Civil Code, liquidated damages may be reduced.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult en = EvalHarness.run(enCase, sequenceStub("get_law_article", List.of(fail, ok)));
        assertEquals(1, en.remainingScriptTurns(), "EN failed-then-succeeded should not trigger corrective round");
        assertFalse(assistantAnswerText(en).toLowerCase().contains("unverified"), assistantAnswerText(en));
    }

    @Test
    @DisplayName("不误标 4：回答里没引法条（中英文）")
    void answerWithoutStatuteCitationIsNotMarkedUnverified() {
        String fail = runLegalTool(502, "{\"error\":\"upstream_failed\",\"message\":\"bad gateway\"}", true).result().output();

        EvalHarness.RunResult zh = replayWithToolOutput("nocite-zh", "违约金一般怎么处理", fail, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>实务中，违约金明显高于实际损失时，可以结合合同约定与损失证据请求法院酌情调整。</final>",
                "<final>不应执行这一轮</final>"));
        assertEquals(1, zh.remainingScriptTurns(), "未引法条不应触发补标");
        assertFalse(assistantAnswerText(zh).contains("未核实"), assistantAnswerText(zh));

        EvalHarness.RunResult en = replayWithToolOutput("nocite-en", "How are liquidated damages handled?", fail, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>In practice, courts weigh the agreed liquidated damages against actual losses when deciding whether to adjust them.</final>",
                "<final>should not run</final>"));
        assertEquals(1, en.remainingScriptTurns(), "EN no-citation answer should not trigger corrective round");
        assertFalse(assistantAnswerText(en).toLowerCase().contains("unverified"), assistantAnswerText(en));
    }

    @Test
    @DisplayName("不误标 5：已经自己标了「未核实」/ unverified，不能重复标（中英文）")
    void alreadyMarkedUnverifiedIsNotDoubleMarked() {
        String fail = runLegalTool(402, "{\"error\":\"no_credits\",\"message\":\"no credits\"}", true).result().output();

        EvalHarness.RunResult zh = replayWithToolOutput("marked-zh", "违约金约定过高能不能调低", fail, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>按《民法典》第585条（未核实），可以请求法院适当减少。</final>",
                "<final>不应执行这一轮</final>"));
        assertEquals(1, zh.remainingScriptTurns(), "已自标未核实不应重复触发补标");
        String zhOut = assistantAnswerText(zh);
        assertEquals(1, countOccurrences(zhOut, "未核实"), "不应重复标未核实: " + zhOut);

        EvalHarness.RunResult en = replayWithToolOutput("marked-en", "Can liquidated damages be reduced?", fail, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>Under Article 585 of the Civil Code (unverified), a party may request a reduction.</final>",
                "<final>should not run</final>"));
        assertEquals(1, en.remainingScriptTurns(), "EN already marked unverified should not trigger corrective round");
        String enOut = assistantAnswerText(en).toLowerCase();
        assertEquals(1, countOccurrences(enOut, "unverified"), "Should not double-mark unverified: " + enOut);
    }

    @Test
    @DisplayName("不误标 6：同一回合查两条、一条成一条没成，只标没成的那条（中英文）")
    void twoArticlesOneSucceededOneFailedMarksOnlyTheFailedOne() {
        String ok585 = runLegalTool(200, rpc(false, ARTICLE_585_TEXT), true).result().output();
        String fail584 = runLegalTool(502, "{\"error\":\"upstream_failed\",\"message\":\"bad gateway\"}", true).result().output();
        assertTrue(LegalTools.isVendorUnavailable(fail584), fail584);

        // 中文：585 查成、584 没查成；模型两条都引且都没标，并在补标轮拒不补标 -> 提醒与兜底均只点名 584、不点名 585
        EvalCase zhCase = new EvalCase();
        zhCase.id = "partial-zh";
        zhCase.mode = "AGENT";
        zhCase.userInput = "民法典第585条和第584条分别怎么规定";
        zhCase.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"584\")</tool_code>",
                "<final>按《民法典》第585条可以约定违约金，按《民法典》第584条可以主张损失赔偿。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult zh = EvalHarness.run(zhCase, sequenceStub("get_law_article", List.of(ok585, fail584)));
        assertEquals(0, zh.remainingScriptTurns(), "存在未查成条文时应触发补标");
        String zhPrompt = zh.promptTexts().stream().filter(p -> p.contains("[系统提醒]") || p.contains("[System reminder]"))
                .findFirst().orElse("");
        int remIdx = zhPrompt.contains("[系统提醒]") ? zhPrompt.lastIndexOf("[系统提醒]") : zhPrompt.lastIndexOf("[System reminder]");
        String zhReminder = remIdx >= 0 ? zhPrompt.substring(remIdx) : "";
        assertTrue(zhReminder.contains("584"), "提醒应点名未查成的 584: " + zhReminder);
        assertFalse(zhReminder.contains("585"), "提醒不应点名已查成的 585: " + zhReminder);
        String zhStreamed = assistantAnswerText(zh);
        int zhIdx = zhStreamed.lastIndexOf("未核实");
        assertTrue(zhIdx >= 0, "兜底应附未核实说明: " + zhStreamed);
        String zhNotice = zhStreamed.substring(zhIdx);
        assertTrue(zhNotice.contains("584"), "兜底只应标 584: " + zhNotice);
        assertFalse(zhNotice.contains("585"), "兜底不应误标已查成的 585: " + zhNotice);

        // 英文：Article 585 succeeded, Article 584 failed
        EvalCase enCase = new EvalCase();
        enCase.id = "partial-en";
        enCase.mode = "AGENT";
        enCase.userInput = "Explain Articles 585 and 584 of the Civil Code";
        enCase.turns = turnsOf(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"584\")</tool_code>",
                "<final>Under Article 585 of the Civil Code liquidated damages may be agreed, and under Article 584 of the Civil Code losses may be claimed.</final>",
                "<final>Please review.</final>");
        EvalHarness.RunResult en = EvalHarness.run(enCase, sequenceStub("get_law_article", List.of(ok585, fail584)));
        assertEquals(0, en.remainingScriptTurns(), "EN partial failure should trigger corrective round");
        String enStreamed = assistantAnswerText(en);
        int enIdx = enStreamed.toLowerCase().lastIndexOf("unverified");
        assertTrue(enIdx >= 0, "EN fallback must append Unverified notice: " + enStreamed);
        String enNotice = enStreamed.substring(enIdx);
        assertTrue(enNotice.contains("584"), "EN notice must name failed 584: " + enNotice);
        assertFalse(enNotice.contains("585"), "EN notice must NOT name verified 585: " + enNotice);
    }

    @ParameterizedTest(name = "账户受阻不带 Error 前缀且中英文均标未核实: {0} en={1}")
    @CsvSource({"NO_CREDITS,false", "NO_CREDITS,true", "NOT_CONNECTED,false", "NOT_CONNECTED,true", "UNAUTHORIZED,false", "UNAUTHORIZED,true"})
    void accountBlockedHasNoErrorPrefixInZhAndEn(GatewayException.Kind kind, boolean english) {
        AppLanguageService app = mock(AppLanguageService.class);
        when(app.isEnglish()).thenReturn(english);
        when(app.language()).thenReturn(english ? "en-US" : "zh-CN");
        LangText.register(app);

        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(anyString(), anyString(), anyMap())).thenThrow(new GatewayException(kind, "synthetic"));
        SseEmitterService sse = mock(SseEmitterService.class);
        ToolRegistry registry = new ToolRegistry(List.of(new LegalTools(null, channel, null)),
                new PluginService(), new ClientCapabilityService());
        ReflectionTestUtils.setField(registry, "sseEmitterService", sse);
        registry.init();

        for (var entry : Map.of(
                "get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                "law_search", "{\"query\":\"民法典第585条\"}").entrySet()) {
            var res = registry.execute(entry.getKey(), entry.getValue(), new ToolContext(1L, "conv-acct", 7L, null));
            assertTrue(res.success(), "账户受阻不计入连续失败纠正: " + res.output());
            assertFalse(res.output().stripLeading().startsWith("Error"), "不得以 Error 开头: " + res.output());
            assertFalse(res.output().stripLeading().startsWith("错误"), "不得以 错误 开头: " + res.output());
            assertTrue(LegalTools.isVendorUnavailable(res.output()), res.output());
            assertTrue(res.output().contains(english ? "unverified" : "未核实"), res.output());
        }
        verify(sse, times(2)).send(eq("conv-acct"), eq("account_action_required"), any());
    }

    @Test
    @DisplayName("复核用例：余额用完后写「经核实」仍被拦并补标")
    void claimedVerifiedWithJingHeShiStillTriggersUnverifiedNotice() {
        String fail = runLegalTool(402, "{\"error\":\"no_credits\",\"message\":\"no credits\"}", true).result().output();
        assertTrue(LegalTools.isVendorUnavailable(fail), fail);

        EvalHarness.RunResult zh = replayWithToolOutput("jingheshi-zh", "违约金能不能调低", fail, List.of(
                "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"585\")</tool_code>",
                "<final>经核实，按《民法典》第585条可以酌减。</final>",
                "<final>更正：上述《民法典》第585条未能从权威法源核实（未核实）。</final>"));
        assertEquals(0, zh.remainingScriptTurns(), "写「经核实」必须触发补标轮");
        assertTrue(assistantAnswerText(zh).contains("未核实"), assistantAnswerText(zh));

        // 即使回答同时写了「经核实」与「未核实」，LawSourceDownPolicy 仍应判为自相矛盾并触发提醒
        LawSourceDownPolicy policy = new LawSourceDownPolicy();
        policy.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, fail);
        assertNotNull(LawReminderProbe.remind(policy, "经核实，按《民法典》第585条可以酌减（未核实）。"),
                "同时写「经核实」与「未核实」仍应触发提醒/兜底");
        assertNull(LawReminderProbe.remind(policy, "未经核实：按《民法典》第585条可以酌减。"),
                "「未经核实」不能误判为自称已核实");
    }

    @ParameterizedTest(name = "软跳过与预算上限中英文前缀均不被当成已查成来源: en={0}")
    @CsvSource({"false", "true"})
    void budgetAndSoftSkipLocalizedZhAndEnNeverCountAsVerifiedSource(boolean english) {
        AppLanguageService app = mock(AppLanguageService.class);
        when(app.isEnglish()).thenReturn(english);
        when(app.language()).thenReturn(english ? "en-US" : "zh-CN");
        LangText.register(app);

        PkulawChannel budgetChannel = mock(PkulawChannel.class);
        when(budgetChannel.callTool(anyString(), anyString(), anyMap()))
                .thenThrow(new GatewayException(GatewayException.Kind.BUDGET_EXCEEDED, "budget cap"));
        ToolRegistry budgetReg = new ToolRegistry(List.of(new LegalTools(null, budgetChannel, null)),
                new PluginService(), new ClientCapabilityService());
        budgetReg.init();
        var budgetRes = budgetReg.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                new ToolContext(1L, "conv-budget", 7L, null));
        assertTrue(budgetRes.success(), "预算上限不计入连续失败: " + budgetRes.output());
        assertFalse(budgetRes.output().stripLeading().startsWith("Error"), budgetRes.output());
        // 0.100.0 设计（dev-board#3047）：预算上限是软跳过，不带不可用标记、不收回其他法宝工具；所查条文仍记为未查到
        assertFalse(LegalTools.isVendorUnavailable(budgetRes.output()), budgetRes.output());
        assertTrue(budgetRes.output().startsWith(english ? "Statute lookup is unavailable" : "法规检索本次不可用"),
                budgetRes.output());

        // 中英文「没查到/不可用」前缀即使不带标记，也不能被当成已查成法条
        PkulawChannel badReqChannel = mock(PkulawChannel.class);
        when(badReqChannel.callTool(anyString(), anyString(), anyMap()))
                .thenThrow(new GatewayException(GatewayException.Kind.BAD_REQUEST, "bad param"));
        ToolRegistry badReqReg = new ToolRegistry(List.of(new LegalTools(null, badReqChannel, null)),
                new PluginService(), new ClientCapabilityService());
        badReqReg.init();
        var badReqRes = badReqReg.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                new ToolContext(1L, "conv-badreq", 7L, null));
        assertTrue(badReqRes.success(), badReqRes.output());
        assertTrue(badReqRes.output().startsWith(english ? "Statute lookup is unavailable" : "法规检索本次不可用"),
                badReqRes.output());

        LawSourceDownPolicy policy = new LawSourceDownPolicy();
        policy.noteUnavailable(null, null);
        policy.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, badReqRes.output());
        String notice = LawReminderProbe.remind(policy, english
                ? "Under Article 585 of the Civil Code, liquidated damages may be reduced."
                : "按《民法典》第585条，当事人可以请求法院适当减少违约金。");
        assertNotNull(notice, "软跳过中英文输出都不能被当成已核实来源");
        assertTrue(english ? notice.toLowerCase().contains("unverified") : notice.contains("未核实"), notice);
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

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
