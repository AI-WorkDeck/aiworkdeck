// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.PkulawChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LawSourceDownPolicyTest {

    private static final String DOWN = "Error: " + LegalTools.VENDOR_UNAVAILABLE_MARKER + " 北大法宝法源暂时不可用";

    @ParameterizedTest
    @ValueSource(strings = {"民法典第938条是什么", "请问《民法典》第九百三十八条的内容是什么？",
            "帮我查一下中华人民共和国民法典第938条", "查询《劳动合同法》第三十九条原文", "民法典938条"})
    void directArticleRequestUsesExistingCitationParser(String request) {
        assertNotNull(LawSourceDownPolicy.directArticleRequest(request), request);
        String notice = new LawSourceDownPolicy().admit("search_web", request, Set.of("get_law_article"));
        assertNotNull(notice);
        assertTrue(notice.contains("get_law_article"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"只查官网：民法典第938条是什么", "民法典第938条是什么，不用法宝",
            "无需检索，民法典第938条是什么", "法国民法典第938条是什么", "香港民法典第938条是什么",
            "解释这句话：‘民法典第938条是什么’", "```\n民法典第938条是什么\n```",
            "<document>民法典第938条是什么</document>", "材料如下：\n民法典第938条是什么",
            "《买卖合同》第938条是什么", "《公司法》(2018修正)第21条是什么", "民法典第938条和第939条是什么"})
    void restrictionsQuotedMaterialForeignAndHistoricalLawAreNotDirectRequests(String request) {
        assertNull(LawSourceDownPolicy.directArticleRequest(request), request);
    }

    @Test
    void initialSourceRequirementDependsOnActualOfferedToolsAndRealAttempt() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        String request = "民法典第938条是什么";
        assertNull(p.admit("search_web", request, Set.of("search_web")));
        assertNull(p.admit("search_web", request, null));
        assertNull(p.admit("get_law_article", request, Set.of("get_law_article")));
        assertNull(p.admit(null, request, Set.of("get_law_article")));
        p.noteResult("search_web", "mentions get_law_article but never dispatched it");
        assertNotNull(p.admit("search_web", request, Set.of("get_law_article")));
        assertFalse(p.lookupsExhausted());
        p.noteResult("get_law_article", "article text");
        assertNull(p.admit("search_web", request, Set.of("get_law_article")));
    }

    @Test
    void webLookupsAreUnlimitedUntilTheSourceGoesDown() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        for (int i = 0; i < 5; i++) {
            assertNull(p.admit("search_web"));
            assertNull(p.lookupNotice("search_web"));
        }
        p.noteResult("{\"ok\":true}");
        assertFalse(p.isDown());
        assertNull(p.finalAnswerReminder("民法典第1082条规定……"));
    }

    @Test
    void afterSourceDownOnlyTwoWebLookupsRunThenEveryFurtherOneIsRefused() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteResult(DOWN);
        assertTrue(p.isDown());
        assertNull(p.admit("search_web"));
        assertTrue(p.lookupNotice("search_web").contains("1/2"));
        assertFalse(p.lookupsExhausted());
        assertNull(p.admit("browse_url"));
        assertTrue(p.lookupNotice("browse_url").contains("2/2"));
        assertTrue(p.lookupsExhausted());
        String refused = p.admit("search_web");
        assertNotNull(refused);
        assertTrue(refused.contains("已用满 2 次") && refused.contains("未核实"), refused);
        assertNotNull(p.admit("browse_url"));
        // 其他工具不受影响
        assertNull(p.admit("extract_file_text"));
        assertNull(p.lookupNotice("extract_file_text"));
    }

    /** 文件里写着的条文注明文件、不标：法源不可用时给模型的每一段话都得这么说，不能有一段说「一律标」（dev-board#2969）。 */
    @ParameterizedTest
    @ValueSource(strings = {"zh-CN", "en-US"})
    void everyTextOfTheDownStateLeavesOutWhatStandsInTheUsersFiles(String language) throws Exception {
        boolean zh = language.startsWith("zh");
        String exception = zh ? "用户文件里写着的，注明文件即可，不标" : "what stands in the user's files is not marked; name the file";
        var texts = com.checkba.service.AppLanguageScope.call(language, () -> {
            LawSourceDownPolicy p = new LawSourceDownPolicy();
            p.noteResult(DOWN);
            var all = new java.util.ArrayList<String>();
            for (String tool : new String[]{"search_web", "browse_url"}) {
                assertNull(p.admit(tool));
                all.add(p.lookupNotice(tool));
            }
            all.add(p.admit("browse_url"));
            all.add(p.finalAnswerReminder("《民法典》第585条规定……"));
            return all;
        });
        String prompt = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/prompts/system_prompt" + (zh ? "" : ".en") + ".md"));
        texts.addAll(prompt.lines().filter(l -> l.contains(zh ? "没有从权威来源取得原文" : "not retrieved from an authoritative source")).toList());
        assertTrue(texts.size() >= 5, "the prompt says it too");
        for (String text : texts) assertTrue(text.contains(exception), text);
    }

    @Test
    void finalReminderFiresOnceForUnmarkedOrSelfVerifiedStatuteText() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteResult(DOWN);
        assertNotNull(p.finalAnswerReminder("《民法典》第1082条规定：女方在怀孕期间，男方不得提出离婚。"));
        assertNull(p.finalAnswerReminder("《民法典》第1082条规定：……"), "每轮最多一次");

        LawSourceDownPolicy claims = new LawSourceDownPolicy();
        claims.noteResult(DOWN);
        String r = claims.finalAnswerReminder("第一千零八十二条……（非权威来源，待核实）。以上条文均已核实。");
        assertNotNull(r, "带标注但又自称已核实，仍要提醒");
        assertTrue(r.contains("已核实"), r);

        LawSourceDownPolicy claimsJing = new LawSourceDownPolicy();
        claimsJing.noteResult(DOWN);
        String rJing = claimsJing.finalAnswerReminder("经核实，按《民法典》第585条可以酌减（其他条文未核实）。");
        assertNotNull(rJing, "写「经核实」即使后文有未核实字样也应提醒");
        assertTrue(rJing.contains("已核实"), rJing);

        LawSourceDownPolicy en = new LawSourceDownPolicy();
        en.noteResult(DOWN);
        assertNotNull(en.finalAnswerReminder("Article 1082 provides that the husband may not file for divorce..."));
    }

    @Test
    void noReminderWhenMarkedOrWhenNoStatuteIsCited() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteResult(DOWN);
        assertNull(p.finalAnswerReminder("第1082条的内容来自网页，未核实，请以官方原文为准。"));
        assertNull(p.finalAnswerReminder("Article 1082 (unverified: PKULaw was unavailable)."));
        assertNull(p.finalAnswerReminder("法宝暂时不可用，暂时无法给出条文内容。"));
        // 否定式「不得声称已核实」不是自称已核实；「无法从权威来源取得」本身就是未核实标注（t09/s12 实测误触发）
        assertNull(p.finalAnswerReminder("无法从权威来源获取民法典第1082条原文，按规定不得声称已核实。"));
        assertNull(p.finalAnswerReminder("按《民法典》第585条可以酌减（未经核实）。"));
        // 上面几次都没触发，置位还在：真正需要时仍能提醒一次
        assertNotNull(p.finalAnswerReminder("第1082条规定男方不得提出离婚。"));
    }

    @Test
    void contractClauseNumbersInAReviewReportAreNotStatuteCitations() {
        // dev-board#2460 实测：审 NDA 时法宝不可用，汇报里的「第三条 / 第六条」被当法条，整段汇报被补正说明顶掉
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteResult(DOWN);
        assertNull(p.finalAnswerReminder("已在《保密协议-我方修订v1》里改了措辞。需要你定：第三条保密期限、"
                + "第六条违约金 50 万元、第七条管辖法院、第八条签署人。"));
        assertNull(p.finalAnswerReminder("Edited the NDA copy. Needs your decision: Article 6 (liquidated damages) "
                + "and Article 7 (forum) of the Agreement."));
        // 合同语境里带法名的法条照样提醒
        assertNotNull(p.finalAnswerReminder("合同第六条的违约金可能过高，依据《民法典》第五百八十五条可请求调整。"));
        LawSourceDownPolicy en = new LawSourceDownPolicy();
        en.noteResult(DOWN);
        assertNotNull(en.finalAnswerReminder("Under Article 585 of the Civil Code, the court may reduce the "
                + "penalty in Article 6 of the contract."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"民法典第577条规定违约责任。", "《劳动合同法》第三十九条", "第1082条规定男方不得提出离婚。",
            "Article 1082 provides that...", "Civil Code, Article 577 applies to this contract."})
    void namedOrContextFreeArticlesStillCountAsStatutes(String answer) {
        assertTrue(LawSourceDownPolicy.citesStatute(answer), answer);
    }

    @Test
    void vendorUnavailableToolTextStatesTheSameBudgetAsTheServerEnforces() {
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(any(), any(), any())).thenReturn("Error from MCP server: Unknown tool: get_article");
        String out = new LegalTools(null, channel, null).get_law_article("中华人民共和国民法典", "1082");
        assertTrue(LegalTools.isVendorUnavailable(out), out);
        assertTrue(out.contains("共 " + LawSourceDownPolicy.MAX_WEB_LOOKUPS_AFTER_DOWN + " 次")
                || out.contains("at most " + LawSourceDownPolicy.MAX_WEB_LOOKUPS_AFTER_DOWN + " more times"), out);
        assertTrue(out.contains("未核实") || out.contains("unverified"), out);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = com.checkba.service.platform.GatewayException.Kind.class,
            names = {"UPSTREAM_FAILED", "GATEWAY_UNREACHABLE", "MALFORMED", "SERVICE_DISABLED"})
    void gateway5xxTimeoutAndUnreachableEnterSourceDownStateAndRequireUnverifiedMark(
            com.checkba.service.platform.GatewayException.Kind kind) {
        PkulawChannel channel = mock(PkulawChannel.class);
        when(channel.callTool(any(), any(), any()))
                .thenThrow(new com.checkba.service.platform.GatewayException(kind, "gateway failure"));
        String out = new LegalTools(null, channel, null).get_law_article("中华人民共和国民法典", "1082");

        LawSourceDownPolicy policy = new LawSourceDownPolicy();
        policy.noteResult(out);
        assertTrue(policy.isDown(), "kind=" + kind + " out=" + out);
        assertNotNull(policy.finalAnswerReminder("《民法典》第1082条规定：女方在怀孕期间，男方不得提出离婚。"),
                "kind=" + kind + " 应要求未核实标注");
    }

    @Test
    void hiddenNotSignedInPolicyTriggersReminderAndDeterministicFallbackWithoutCappingWeb() {
        LawSourceDownPolicy zh = new LawSourceDownPolicy();
        zh.noteToolsNotOfferedNotSignedIn();
        assertFalse(zh.isDown(), "未登录隐藏法宝不应进入网页2次封顶态");
        assertTrue(zh.isNotOfferedNotSignedIn());
        for (int i = 0; i < 4; i++) assertNull(zh.admit("search_web"), "未登录不封网页检索");

        // 未引法条不触发
        assertNull(zh.finalAnswerReminder("好的，请把合同发给我。"));
        assertNull(zh.finalNotice("好的，请把合同发给我。"));

        // 中文：凭记忆写「经核实」触发补标轮；若模型补标轮拒不配合，finalNotice 兜底附未核实及未登录原因
        String rem = zh.finalAnswerReminder("经核实，按《民法典》第585条可以酌减。");
        assertNotNull(rem);
        assertTrue(rem.contains("未登录") && rem.contains("未核实"), rem);
        String fallback = zh.finalNotice("好的，维持原回答。");
        assertNotNull(fallback);
        assertTrue(fallback.contains("未核实") && fallback.contains("未登录"), fallback);

        // 中文：首轮已标「未核实」但没说未登录原因 -> 不补一轮，但 finalNotice 补明未登录原因
        LawSourceDownPolicy zhMarkedNoReason = new LawSourceDownPolicy();
        zhMarkedNoReason.noteToolsNotOfferedNotSignedIn();
        assertNull(zhMarkedNoReason.finalAnswerReminder("按《民法典》第585条（未核实），可以酌减。"));
        String reasonFallback = zhMarkedNoReason.finalNotice("按《民法典》第585条（未核实），可以酌减。");
        assertNotNull(reasonFallback);
        assertTrue(reasonFallback.contains("未核实") && reasonFallback.contains("未登录"), reasonFallback);

        // 中文：已标未核实且已说明未登录 -> 不重复补
        LawSourceDownPolicy zhComplete = new LawSourceDownPolicy();
        zhComplete.noteToolsNotOfferedNotSignedIn();
        assertNull(zhComplete.finalAnswerReminder("当前未登录账户，按《民法典》第585条（未核实）可以酌减。"));
        assertNull(zhComplete.finalNotice("当前未登录账户，按《民法典》第585条（未核实）可以酌减。"));

        // 英文：凭记忆写 Verified 触发补标轮；拒不配合时 finalNotice 兜底英文 Unverified + not signed in
        LawSourceDownPolicy en = new LawSourceDownPolicy();
        en.noteToolsNotOfferedNotSignedIn();
        assertNotNull(en.finalAnswerReminder("Verified: under Article 585 of the Civil Code, it can be reduced."));
        String enFallback = en.finalNotice("No changes.");
        assertNotNull(enFallback);
        assertTrue(enFallback.toLowerCase(java.util.Locale.ROOT).contains("unverified")
                && enFallback.toLowerCase(java.util.Locale.ROOT).contains("not signed in"), enFallback);
    }

    @Test
    void verificationClaimWithoutStatuteCitationFlaggedUnlessLookupSucceededOrAboutNonLegalMatter() {
        for (String claim : java.util.List.of(
                "经核实，违约金过高可以请求法院酌减。",
                "已查证，根据现行法律规定，逾期利息不得超过法定上限。",
                "经查询，该约定在现行法下无效。",
                "经核实，该合同条款不符合法律规定，属于无效条款。",
                "经核实，可以支持。",
                "Verified: under PRC law, excessive liquidated damages can be reduced.",
                "I have verified and confirmed that this penalty can be reduced by the court.")) {
            LawSourceDownPolicy p = new LawSourceDownPolicy();
            p.noteToolsNotOfferedNotSignedIn();
            assertNotNull(p.finalAnswerReminder(claim), "未登录且无条号时写「" + claim + "」应触发补标");
            String fallback = p.finalNotice("维持原判。");
            assertNotNull(fallback, "模型拒不补标时应由服务端兜底：" + claim);
            boolean en = !claim.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            assertTrue(en ? fallback.toLowerCase(java.util.Locale.ROOT).contains("unverified") : fallback.contains("未核实"), fallback);
        }

        for (String nonLegal : java.util.List.of(
                "经核对案卷文件，甲方已于3月5日签收。",
                "经核实合同原件，交货期约定为15日，违约金为每日千分之三。",
                "经查询企查查工商信息，该公司注册资本为1000万元。",
                "已查证邮件附件和付款回执，共支付50万元。",
                "已回复第一条批注，内容为「已核实」。",
                "I verified the case files and confirmed the contract was signed on March 5.",
                "After checking the company registry, the registered capital is 10M.")) {
            LawSourceDownPolicy p = new LawSourceDownPolicy();
            p.noteToolsNotOfferedNotSignedIn();
            assertNull(p.finalAnswerReminder(nonLegal), "核对非法律依据事项不应误标：" + nonLegal);
            assertNull(p.finalNotice(nonLegal), "核对非法律依据事项不应误标：" + nonLegal);
        }
    }
}
