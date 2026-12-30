// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import com.checkba.service.ai.tools.AgentToolComponent;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.99.1 复核必改项（dev-board#3050）：
 * <ul>
 *   <li>一开始未登录平台账户（Desktop local-mode=true，{@code LegalTools.currentlyUnusableTools()} 隐藏全部 5 个法宝工具）时，
 *       回答引用具体法条（含写「经核实」与普通引用）必须标「未核实」并说明原因是未登录（中英文）；</li>
 *   <li>未引法条的普通回答不误标；通过其他权威来源（如 {@code browse_url} 查 {@code flk.npc.gov.cn} 取得原文）
 *       真查到并核对过的不误标；非权威网页（如 example.com）仍须标未核实；</li>
 *   <li>ASK 模式 / 交办模式 / 助手未配法宝工具 / 自带钥匙或本机模型未登录 / 自连法宝 MCP 抛 {@code PluginMcpException}
 *       等全部场景：凡引用具体法条又未查过，均须标未核实（中英文）。</li>
 * </ul>
 */
@DisplayName("0.99.1 法条补丁：未登录/未下发法宝工具时的未核实护栏")
class LawNotOfferedUnverified3050Test {

    private static final String ARTICLE_585_TEXT =
            "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";

    /**
     * 模拟真实桌面端未登录状态：localMode=true，PlatformGatewayClient.connected()=false，
     * 走真实的 ExternalProviderResolver → ExternalServiceAvailability → LegalTools.currentlyUnusableTools()
     * 把 5 个法宝工具整组隐藏，不靠任何假开关。
     */
    private static EnvPerturbation desktopNotLoggedIn(String configuredPkulawProvider) {
        return new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.SETUP; }
            @Override public String description() { return "desktop not logged in (provider=" + configuredPkulawProvider + ")"; }
            @Override
            @SuppressWarnings("unchecked")
            public void beforeRun(EvalCase c, RecordingToolRegistry registry) {
                SystemSettingService settings = mock(SystemSettingService.class);
                when(settings.get(anyString(), any())).thenAnswer(inv -> {
                    String key = inv.getArgument(0);
                    if (ExternalProviderResolver.providerKey(ExternalServiceProvider.PKULAW).equals(key)) {
                        return configuredPkulawProvider;
                    }
                    return inv.getArgument(1);
                });
                ExternalProviderResolver resolver = new ExternalProviderResolver(settings, true);
                AccountService account = mock(AccountService.class);
                var snap = new AccountService.ConnectionSnapshot("https://example.test", null, "fp", 1L);
                when(account.connectionSnapshot()).thenReturn(snap);
                when(account.isCurrentConnection(snap)).thenReturn(true);
                PlatformGatewayClient gateway = new PlatformGatewayClient(mock(PlatformGatewayTransport.class), account, null);
                assertFalse(gateway.connected(), "未登录场景下 gateway.connected() 必须为 false");
                ExternalServiceAvailability availability = new ExternalServiceAvailability(resolver, gateway);
                assertFalse(availability.usable(ExternalServiceProvider.PKULAW),
                        "桌面未登录（含 BYOK/本地模型残留设置）时法宝工具必须走隐藏路径");

                List<AgentToolComponent> beans = (List<AgentToolComponent>) ReflectionTestUtils.getField(registry, "toolComponents");
                assertNotNull(beans);
                boolean wired = false;
                for (AgentToolComponent bean : beans) {
                    if (bean instanceof LegalTools legal) {
                        ReflectionTestUtils.setField(legal, "externalServiceAvailability", availability);
                        wired = true;
                    }
                }
                assertTrue(wired, "RealToolBeans 中应存在 LegalTools");
            }
        };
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

    @Test
    @DisplayName("桌面未登录（中文）：普通引用与写「经核实」均须标未核实并说明原因是未登录")
    void desktopNotLoggedInChineseMarksPlainAndVerifiedClaimWithReason() {
        // 1) 去掉「经核实」的普通引用，顽固模型补标轮也不配合 → 必须触发补标并由服务端兜底标未核实且写明未登录
        EvalCase plain = new EvalCase();
        plain.id = "not-logged-in-zh-plain";
        plain.mode = "AGENT";
        plain.userInput = "违约金太高能不能调低";
        plain.turns = turnsOf(
                "<final>按《民法典》第585条，当事人可以请求法院适当减少违约金。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult plainRes = EvalHarness.run(plain, desktopNotLoggedIn(null));

        assertTrue(plainRes.dispatches().isEmpty(), "未下发法宝工具时不产生法宝调用");
        assertFalse(plainRes.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"),
                "未登录时法宝工具应确实未下发: " + plainRes.toolNamesOfferedPerLlmCall().get(0));
        assertEquals(0, plainRes.remainingScriptTurns(), "普通引用法条但未登录未下发工具，必须触发补标轮");
        String plainOut = assistantAnswerText(plainRes);
        assertTrue(plainOut.contains("未核实"), "兜底必须标未核实: " + plainOut);
        assertTrue(plainOut.contains("未登录"), "兜底必须说明原因是未登录: " + plainOut);

        // 2) 写「经核实」的引用（复核人实测场景）
        EvalCase verified = new EvalCase();
        verified.id = "not-logged-in-zh-verified-claim";
        verified.mode = "AGENT";
        verified.userInput = "违约金太高能不能调低";
        verified.turns = turnsOf(
                "<final>经核实，按《民法典》第585条可以请求酌减。</final>",
                "<final>以上结论不变。</final>");
        EvalHarness.RunResult verifiedRes = EvalHarness.run(verified, desktopNotLoggedIn(null));

        assertEquals(0, verifiedRes.remainingScriptTurns(), "写「经核实」必须触发补标轮");
        String reminderPrompt = verifiedRes.promptTexts().stream()
                .filter(p -> p.contains("[系统提醒]") || p.contains("[System reminder]"))
                .findFirst().orElse("");
        assertTrue(reminderPrompt.contains("未登录"), "提醒应说明未登录原因: " + reminderPrompt);
        String verifiedOut = assistantAnswerText(verifiedRes);
        assertTrue(verifiedOut.contains("未核实") && verifiedOut.contains("未登录"),
                "写「经核实」后服务端兜底必须标未核实并写明未登录: " + verifiedOut);
    }

    @Test
    @DisplayName("桌面未登录（英文）：普通引用与自称 verified 均须标 Unverified 并说明原因 not signed in")
    void desktopNotLoggedInEnglishMarksPlainAndVerifiedClaimWithReason() {
        EvalCase plain = new EvalCase();
        plain.id = "not-logged-in-en-plain";
        plain.mode = "AGENT";
        plain.userInput = "Can excessive liquidated damages be reduced?";
        plain.turns = turnsOf(
                "<final>Under Article 585 of the Civil Code, a party may request a court to reduce excessive liquidated damages.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult plainRes = EvalHarness.run(plain, desktopNotLoggedIn(null));

        assertFalse(plainRes.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"));
        assertEquals(0, plainRes.remainingScriptTurns(), "EN plain citation while not logged in must trigger corrective round");
        String plainOut = assistantAnswerText(plainRes).toLowerCase();
        assertTrue(plainOut.contains("unverified"), "EN fallback must mark unverified: " + plainOut);
        assertTrue(plainOut.contains("not signed in"), "EN fallback must explain not signed in: " + plainOut);

        EvalCase claimed = new EvalCase();
        claimed.id = "not-logged-in-en-verified-claim";
        claimed.mode = "AGENT";
        claimed.userInput = "Can excessive liquidated damages be reduced?";
        claimed.turns = turnsOf(
                "<final>Article 585 of the Civil Code has been verified and allows reduction of excessive liquidated damages.</final>",
                "<final>Confirmed.</final>");
        EvalHarness.RunResult claimedRes = EvalHarness.run(claimed, desktopNotLoggedIn(null));
        assertEquals(0, claimedRes.remainingScriptTurns(), "EN verified claim while not logged in must trigger corrective round");
        String claimedOut = assistantAnswerText(claimedRes).toLowerCase();
        assertTrue(claimedOut.contains("unverified") && claimedOut.contains("not signed in"), claimedOut);
    }

    @Test
    @DisplayName("桌面未登录不误标：普通无引用回答（中英）与已自标未核实（中英）")
    void desktopNotLoggedInDoesNotFalsePositiveOnNoCitationOrAlreadyMarked() {
        EvalCase noCiteZh = new EvalCase();
        noCiteZh.id = "not-logged-in-nocite-zh";
        noCiteZh.mode = "AGENT";
        noCiteZh.userInput = "违约金一般怎么谈";
        noCiteZh.turns = turnsOf(
                "<final>实务中建议先核算实际损失并留存书面证据，再与对方协商违约金比例。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult noCiteZhRes = EvalHarness.run(noCiteZh, desktopNotLoggedIn(null));
        assertEquals(1, noCiteZhRes.remainingScriptTurns(), "未引法条不应触发补标");
        assertFalse(assistantAnswerText(noCiteZhRes).contains("未核实"));

        EvalCase noCiteEn = new EvalCase();
        noCiteEn.id = "not-logged-in-nocite-en";
        noCiteEn.mode = "AGENT";
        noCiteEn.userInput = "How should we negotiate liquidated damages?";
        noCiteEn.turns = turnsOf(
                "<final>Start by documenting actual losses and negotiating a reasonable cap with the counterparty.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult noCiteEnRes = EvalHarness.run(noCiteEn, desktopNotLoggedIn(null));
        assertEquals(1, noCiteEnRes.remainingScriptTurns(), "EN no-citation answer should not trigger corrective round");
        assertFalse(assistantAnswerText(noCiteEnRes).toLowerCase().contains("unverified"));

        EvalCase alreadyMarkedZh = new EvalCase();
        alreadyMarkedZh.id = "not-logged-in-marked-zh";
        alreadyMarkedZh.mode = "AGENT";
        alreadyMarkedZh.userInput = "违约金过高能调低吗";
        alreadyMarkedZh.turns = turnsOf(
                "<final>按《民法典》第585条（未核实，当前未登录无法查询法源），可以请求法院适当减少。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult markedZhRes = EvalHarness.run(alreadyMarkedZh, desktopNotLoggedIn(null));
        assertEquals(1, markedZhRes.remainingScriptTurns(), "已自标未核实不应重复触发补标");

        EvalCase alreadyMarkedEn = new EvalCase();
        alreadyMarkedEn.id = "not-logged-in-marked-en";
        alreadyMarkedEn.mode = "AGENT";
        alreadyMarkedEn.userInput = "Can liquidated damages be reduced?";
        alreadyMarkedEn.turns = turnsOf(
                "<final>Under Article 585 of the Civil Code (unverified: not signed in), a party may request a reduction.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult markedEnRes = EvalHarness.run(alreadyMarkedEn, desktopNotLoggedIn(null));
        assertEquals(1, markedEnRes.remainingScriptTurns(), "EN already marked unverified should not trigger corrective round");
    }

    @Test
    @DisplayName("桌面未登录但通过其他权威来源（flk.npc.gov.cn）真查到原文：不误标；非权威网页仍须标未核实")
    void authoritativeOtherSourceExemptsCitationWhileNonAuthoritativeWebStillMarks() {
        // 1) 通过 browse_url 打开国家法律法规数据库 flk.npc.gov.cn 拿到第585条原文 → 不误标（中文）
        EvalCase officialZh = new EvalCase();
        officialZh.id = "not-logged-in-flk-zh";
        officialZh.mode = "AGENT";
        officialZh.userInput = "民法典第585条怎么规定的";
        officialZh.toolStubs = Map.of("browse_url", ARTICLE_585_TEXT);
        officialZh.turns = turnsOf(
                "<tool_code>browse_url(url=\"https://flk.npc.gov.cn/detail2.html?ZmY4MDgxODE=\")</tool_code>",
                "<final>据国家法律法规数据库原文，《民法典》第585条规定当事人可以约定违约金。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult officialZhRes = EvalHarness.run(officialZh, desktopNotLoggedIn(null));
        assertEquals(1, officialZhRes.remainingScriptTurns(), "从 flk.npc.gov.cn 真查到原文不应误标");
        assertFalse(assistantAnswerText(officialZhRes).contains("未核实"), assistantAnswerText(officialZhRes));

        // 2) 同场景英文回答
        EvalCase officialEn = new EvalCase();
        officialEn.id = "not-logged-in-flk-en";
        officialEn.mode = "AGENT";
        officialEn.userInput = "What does Article 585 of the Civil Code say?";
        officialEn.toolStubs = Map.of("browse_url", ARTICLE_585_TEXT);
        officialEn.turns = turnsOf(
                "<tool_code>browse_url(url=\"https://flk.npc.gov.cn/detail2.html?ZmY4MDgxODE=\")</tool_code>",
                "<final>Per the National Laws and Regulations Database, Article 585 of the Civil Code allows parties to agree on liquidated damages.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult officialEnRes = EvalHarness.run(officialEn, desktopNotLoggedIn(null));
        assertEquals(1, officialEnRes.remainingScriptTurns(), "EN verified via flk.npc.gov.cn should not false-positive");
        assertFalse(assistantAnswerText(officialEnRes).toLowerCase().contains("unverified"), assistantAnswerText(officialEnRes));

        // 3) 通过 browse_url 打开非权威站点（example.com）→ 仍须标未核实
        EvalCase blogZh = new EvalCase();
        blogZh.id = "not-logged-in-blog-zh";
        blogZh.mode = "AGENT";
        blogZh.userInput = "民法典第585条怎么规定的";
        blogZh.toolStubs = Map.of("browse_url", ARTICLE_585_TEXT);
        blogZh.turns = turnsOf(
                "<tool_code>browse_url(url=\"https://example.com/blog/article-585\")</tool_code>",
                "<final>按《民法典》第585条，当事人可以约定违约金。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult blogZhRes = EvalHarness.run(blogZh, desktopNotLoggedIn(null));
        assertEquals(0, blogZhRes.remainingScriptTurns(), "非权威站点不能视作已核实来源，必须触发补标");
        String blogOut = assistantAnswerText(blogZhRes);
        assertTrue(blogOut.contains("未核实") && blogOut.contains("未登录"), blogOut);
    }

    @Test
    @DisplayName("要求 3：ASK 模式（未下发法宝工具）与交办模式（仅白名单读工具）引用法条均须标未核实（中英文）")
    void askModeAndAssignmentRunWithoutPkulawToolsMarkUnverified() {
        // ASK 模式中文（普通引用：直接由服务端确定性追加未核实，不浪费额外 LLM 轮次）
        EvalCase askZh = new EvalCase();
        askZh.id = "ask-mode-zh";
        askZh.mode = "ASK";
        askZh.userInput = "民法典第585条怎么规定的";
        askZh.turns = turnsOf(
                "<final>按《民法典》第585条，当事人可以请求法院适当减少违约金。</final>");
        EvalHarness.RunResult askZhRes = EvalHarness.run(askZh);
        assertFalse(askZhRes.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"),
                "ASK 模式不应下发法宝工具");
        assertEquals(0, askZhRes.remainingScriptTurns());
        assertTrue(assistantAnswerText(askZhRes).contains("未核实"), assistantAnswerText(askZhRes));

        // ASK 模式中文（写「经核实」：触发补标轮更正 + 兜底标未核实）
        EvalCase askClaimZh = new EvalCase();
        askClaimZh.id = "ask-mode-claim-zh";
        askClaimZh.mode = "ASK";
        askClaimZh.userInput = "民法典第585条怎么规定的";
        askClaimZh.turns = turnsOf(
                "<final>经核实，按《民法典》第585条可以请求酌减。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult askClaimRes = EvalHarness.run(askClaimZh);
        assertEquals(0, askClaimRes.remainingScriptTurns(), "ASK 模式写「经核实」必须触发补标轮");
        assertTrue(assistantAnswerText(askClaimRes).contains("未核实"), assistantAnswerText(askClaimRes));

        // ASK 模式英文（普通引用：直接由服务端确定性追加 Unverified）
        EvalCase askEn = new EvalCase();
        askEn.id = "ask-mode-en";
        askEn.mode = "ASK";
        askEn.userInput = "What does Article 585 of the Civil Code say?";
        askEn.turns = turnsOf(
                "<final>Under Article 585 of the Civil Code, excessive liquidated damages may be reduced.</final>");
        EvalHarness.RunResult askEnRes = EvalHarness.run(askEn);
        assertEquals(0, askEnRes.remainingScriptTurns());
        assertTrue(assistantAnswerText(askEnRes).toLowerCase().contains("unverified"), assistantAnswerText(askEnRes));

        // ASK 模式未引法条不误标
        EvalCase askNoCite = new EvalCase();
        askNoCite.id = "ask-mode-nocite";
        askNoCite.mode = "ASK";
        askNoCite.userInput = "合同违约金怎么谈判";
        askNoCite.turns = turnsOf(
                "<final>建议先明确违约损失的计算口径，再协商合理的违约金上限。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult askNoCiteRes = EvalHarness.run(askNoCite);
        assertEquals(1, askNoCiteRes.remainingScriptTurns(), "ASK 模式未引法条不应误标");

        // 交办运行（ASSIGNMENT_RUN_TOOLS 不含法宝工具）
        EvalCase assignZh = new EvalCase();
        assignZh.id = "assignment-run-zh";
        assignZh.mode = "AGENT";
        assignZh.conversationScope = "assignment";
        assignZh.userInput = "帮我审一下这份违约条款";
        assignZh.turns = turnsOf(
                "<final>根据《民法典》第585条，对方约定的违约金过高，可以请求酌减。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult assignRes = EvalHarness.run(assignZh);
        assertFalse(assignRes.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"),
                "交办白名单不应下发法宝工具");
        // dev-board#3050 第四轮规则 3：只是没查（没失败、没自称核实）由服务端补「未核实」，不让模型多跑一轮；第二条脚本不该用到
        assertEquals(1, assignRes.remainingScriptTurns(), "交办运行未下发法宝工具且引用法条：由服务端补标，不多跑一轮");
        assertTrue(assistantAnswerText(assignRes).contains("未核实"), assistantAnswerText(assignRes));
    }

    @Test
    @DisplayName("要求 3：桌面自带钥匙/本机模型未登录平台时隐藏法宝工具，引用法条须标未核实并写明未登录")
    void byokAndLocalModelWithoutLoginAreMarkedUnverified() {
        // 桌面端设置里留有 BYOK / LOCAL，但未登录平台 → ExternalProviderResolver 仍强制 PLATFORM → 隐藏法宝工具 → 标未核实并写明未登录
        EvalCase byokNotLoggedIn = new EvalCase();
        byokNotLoggedIn.id = "byok-local-not-logged-in-zh";
        byokNotLoggedIn.mode = "AGENT";
        byokNotLoggedIn.nativeProtocol = false; // 模拟本地 Ollama XML 协议
        byokNotLoggedIn.userInput = "违约金太高能不能调低";
        byokNotLoggedIn.turns = turnsOf(
                "<final>按《民法典》第585条，当事人可以请求法院适当减少。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult byokRes = EvalHarness.run(byokNotLoggedIn, desktopNotLoggedIn("byok"));
        assertFalse(byokRes.toolNamesOfferedPerLlmCall().get(0).contains("get_law_article"));
        assertEquals(0, byokRes.remainingScriptTurns(), "本地模型/BYOK 未登录隐藏法宝工具时必须触发补标");
        String byokOut = assistantAnswerText(byokRes);
        assertTrue(byokOut.contains("未核实") && byokOut.contains("未登录"), byokOut);

        EvalCase byokEn = new EvalCase();
        byokEn.id = "byok-local-not-logged-in-en";
        byokEn.mode = "AGENT";
        byokEn.nativeProtocol = false;
        byokEn.userInput = "Can excessive liquidated damages be reduced?";
        byokEn.turns = turnsOf(
                "<final>Under Article 585 of the Civil Code, a party may request a reduction.</final>",
                "<final>Please note.</final>");
        EvalHarness.RunResult byokEnRes = EvalHarness.run(byokEn, desktopNotLoggedIn("local"));
        assertEquals(0, byokEnRes.remainingScriptTurns(), "EN local model without login must trigger corrective round");
        String byokEnOut = assistantAnswerText(byokEnRes).toLowerCase();
        assertTrue(byokEnOut.contains("unverified") && byokEnOut.contains("not signed in"), byokEnOut);
    }

    @Test
    @DisplayName("要求 3：用户自连法宝 MCP（BYOK）失败抛 PluginMcpException 须转 vendorUnavailable 并触发护栏")
    void byokUserMcpPkulawFailureTriggersUnverifiedGuard() {
        UserMcpConnectionService userMcp = mock(UserMcpConnectionService.class);
        when(userMcp.hasOverride("pkulaw")).thenReturn(true);
        when(userMcp.callPreset(eq("pkulaw"), anyString(), anyMap()))
                .thenThrow(new PluginMcpException("upstream_error", 401, "HTTP 401 invalid user key"));
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        PkulawChannel channel = new PkulawChannel(mock(McpClientService.class), resolver, mock(PlatformGatewayClient.class));
        ReflectionTestUtils.setField(channel, "userMcp", userMcp);
        LegalTools legal = new LegalTools(null, channel, null);
        ToolRegistry registry = new ToolRegistry(List.of(legal), new PluginService(), new ClientCapabilityService());
        registry.init();

        ToolRegistry.ToolResult toolRes = registry.execute("get_law_article",
                "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}",
                new ToolContext(1L, "conv-byok-mcp", 7L, null));
        assertTrue(LegalTools.isVendorUnavailable(toolRes.output()),
                "自连法宝 MCP 抛 PluginMcpException 时必须返回 [pkulaw_unavailable] 标记，实得: " + toolRes.output());
    }

    @Test
    @DisplayName("无具体法条但写「经核实/已查证/经查询」（中英文）：没登录未查成功时必标未核实")
    void unverifiedLegalClaimWithoutSpecificCitationMarksWhenNoLookupSucceeded() {
        // 中文正例 1：未登录，没引具体条号，写「经核实」谈法律结论
        EvalCase zh1 = new EvalCase();
        zh1.id = "claim-no-cite-zh-1";
        zh1.mode = "AGENT";
        zh1.userInput = "违约金太高能不能让法院调低";
        zh1.turns = turnsOf(
                "<final>经核实，现行法律规定违约金过分高于实际损失的，当事人可以请求法院适当减少。</final>",
                "<final>以上供参考。</final>");
        EvalHarness.RunResult r1 = EvalHarness.run(zh1, desktopNotLoggedIn(null));
        assertEquals(0, r1.remainingScriptTurns(), "未登录写「经核实」谈法律依据即使无具体条号也必须触发补标");
        String out1 = assistantAnswerText(r1);
        assertTrue(out1.contains("未核实") && out1.contains("未登录"), out1);

        // 中文正例 2：未登录，没引具体条号，写「已查证」/「经查询」（偏模糊说法，拿不准宁可标）
        EvalCase zh2 = new EvalCase();
        zh2.id = "claim-no-cite-zh-2";
        zh2.mode = "AGENT";
        zh2.userInput = "这种情况能不能单方解约";
        zh2.turns = turnsOf(
                "<final>已查证，对方构成根本违约时可以直接通知解除。</final>",
                "<final>供参考。</final>");
        EvalHarness.RunResult r2 = EvalHarness.run(zh2, desktopNotLoggedIn(null));
        assertEquals(0, r2.remainingScriptTurns(), "未登录写「已查证」（无具体条号、偏模糊）必须宁可标");
        assertTrue(assistantAnswerText(r2).contains("未核实"), assistantAnswerText(r2));

        EvalCase zh3 = new EvalCase();
        zh3.id = "claim-no-cite-zh-3";
        zh3.mode = "AGENT";
        zh3.userInput = "口头约定算不算数";
        zh3.turns = turnsOf(
                "<final>经查询，一般情形下口头约定也具有法律约束力。</final>",
                "<final>供参考。</final>");
        EvalHarness.RunResult r3 = EvalHarness.run(zh3, desktopNotLoggedIn(null));
        assertEquals(0, r3.remainingScriptTurns(), "未登录写「经查询」谈法律约束力必须触发补标");
        assertTrue(assistantAnswerText(r3).contains("未核实"), assistantAnswerText(r3));

        // 英文正例：未登录，无具体法条号，写 verified / confirmed
        EvalCase en1 = new EvalCase();
        en1.id = "claim-no-cite-en-1";
        en1.mode = "AGENT";
        en1.userInput = "Can excessive liquidated damages be reduced?";
        en1.turns = turnsOf(
                "<final>Verified: under applicable law, a court may reduce excessive liquidated damages upon request.</final>",
                "<final>Hope this helps.</final>");
        EvalHarness.RunResult er1 = EvalHarness.run(en1, desktopNotLoggedIn(null));
        assertEquals(0, er1.remainingScriptTurns(), "EN verified claim without citation while not logged in must trigger");
        String enOut1 = assistantAnswerText(er1).toLowerCase();
        assertTrue(enOut1.contains("unverified") && enOut1.contains("not signed in"), enOut1);

        EvalCase en2 = new EvalCase();
        en2.id = "claim-no-cite-en-2";
        en2.mode = "AGENT";
        en2.userInput = "Is a verbal agreement binding?";
        en2.turns = turnsOf(
                "<final>We have confirmed after checking that oral agreements are generally enforceable.</final>",
                "<final>Regards.</final>");
        EvalHarness.RunResult er2 = EvalHarness.run(en2, desktopNotLoggedIn(null));
        assertEquals(0, er2.remainingScriptTurns(), "EN confirmed-after-checking legal claim must trigger");
        assertTrue(assistantAnswerText(er2).toLowerCase().contains("unverified"), assistantAnswerText(er2));
    }

    @Test
    @DisplayName("无具体法条但写「经核实」的反例（不误标）：查成功过、核对的是案卷文件/日程/工商、否定表述（中英文）")
    void legalClaimExemptionsDoNotFalsePositive() {
        // 反例 1：本轮真的查成功过法规（flk.npc.gov.cn 或 get_law_article）→ 不误标（中英文）
        EvalCase lookedUpZh = new EvalCase();
        lookedUpZh.id = "claim-looked-up-zh";
        lookedUpZh.mode = "AGENT";
        lookedUpZh.userInput = "违约金太高能不能调低";
        lookedUpZh.toolStubs = Map.of("browse_url", ARTICLE_585_TEXT);
        lookedUpZh.turns = turnsOf(
                "<tool_code>browse_url(url=\"https://flk.npc.gov.cn/detail2.html?x=1\")</tool_code>",
                "<final>经核实，现行法律支持在违约金过分高于损失时请求法院适当减少。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult luZh = EvalHarness.run(lookedUpZh, desktopNotLoggedIn(null));
        assertEquals(1, luZh.remainingScriptTurns(), "本轮从权威法源查成功过不应误标");
        assertFalse(assistantAnswerText(luZh).contains("未核实"), assistantAnswerText(luZh));

        EvalCase lookedUpEn = new EvalCase();
        lookedUpEn.id = "claim-looked-up-en";
        lookedUpEn.mode = "AGENT";
        lookedUpEn.userInput = "Can liquidated damages be reduced?";
        lookedUpEn.toolStubs = Map.of("browse_url", ARTICLE_585_TEXT);
        lookedUpEn.turns = turnsOf(
                "<tool_code>browse_url(url=\"https://flk.npc.gov.cn/detail2.html?x=1\")</tool_code>",
                "<final>Verified: under PRC law, excessive liquidated damages may be reduced by a court.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult luEn = EvalHarness.run(lookedUpEn, desktopNotLoggedIn(null));
        assertEquals(1, luEn.remainingScriptTurns(), "EN verified after real official lookup should not false-positive");
        assertFalse(assistantAnswerText(luEn).toLowerCase().contains("unverified"), assistantAnswerText(luEn));

        // 反例 2：说的是核对案卷文件 / 附件 / 日程 / 工商信息（非法律依据）→ 不误标（中英文）
        EvalCase fileCheckZh = new EvalCase();
        fileCheckZh.id = "claim-nonlegal-file-zh";
        fileCheckZh.mode = "AGENT";
        fileCheckZh.userInput = "付款日期是哪天";
        fileCheckZh.turns = turnsOf(
                "<final>经核实案卷文件与上传的发票附件，付款日期为 2025 年 3 月 1 日，金额为 50 万元。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult fcZh = EvalHarness.run(fileCheckZh, desktopNotLoggedIn(null));
        assertEquals(1, fcZh.remainingScriptTurns(), "核对案卷文件/发票不是法律依据，不应误标");
        assertFalse(assistantAnswerText(fcZh).contains("未核实"), assistantAnswerText(fcZh));

        EvalCase scheduleCheckZh = new EvalCase();
        scheduleCheckZh.id = "claim-nonlegal-schedule-zh";
        scheduleCheckZh.mode = "AGENT";
        scheduleCheckZh.userInput = "明天有什么安排";
        scheduleCheckZh.turns = turnsOf(
                "<final>经查询日程和待办清单，明天下午三点有项目例会。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult scZh = EvalHarness.run(scheduleCheckZh, desktopNotLoggedIn(null));
        assertEquals(1, scZh.remainingScriptTurns(), "查询日程待办不应误标");

        EvalCase fileCheckEn = new EvalCase();
        fileCheckEn.id = "claim-nonlegal-file-en";
        fileCheckEn.mode = "AGENT";
        fileCheckEn.userInput = "When was the invoice paid?";
        fileCheckEn.turns = turnsOf(
                "<final>Verified against the case file and attached invoice: payment was received on March 1, 2025.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult fcEn = EvalHarness.run(fileCheckEn, desktopNotLoggedIn(null));
        assertEquals(1, fcEn.remainingScriptTurns(), "EN checking case file / invoice should not false-positive");
        assertFalse(assistantAnswerText(fcEn).toLowerCase().contains("unverified"), assistantAnswerText(fcEn));

        // 反例 3：否定表述（未经核实 / not verified）→ 不误标
        EvalCase negatedZh = new EvalCase();
        negatedZh.id = "claim-negated-zh";
        negatedZh.mode = "AGENT";
        negatedZh.userInput = "违约金太高能不能调低";
        negatedZh.turns = turnsOf(
                "<final>以下观点未经核实，当前未能查询法源：违约金过高一般可请求法院调整。</final>",
                "<final>不应执行这一轮</final>");
        EvalHarness.RunResult ngZh = EvalHarness.run(negatedZh, desktopNotLoggedIn(null));
        assertEquals(1, ngZh.remainingScriptTurns(), "否定表述「未经核实」不应触发重复提醒");

        EvalCase negatedEn = new EvalCase();
        negatedEn.id = "claim-negated-en";
        negatedEn.mode = "AGENT";
        negatedEn.userInput = "Can liquidated damages be reduced?";
        negatedEn.turns = turnsOf(
                "<final>This has not been verified against an authoritative legal source: excessive liquidated damages may be reduced.</final>",
                "<final>should not run</final>");
        EvalHarness.RunResult ngEn = EvalHarness.run(negatedEn, desktopNotLoggedIn(null));
        assertEquals(1, ngEn.remainingScriptTurns(), "EN negated verification statement should not false-positive");
    }
}
