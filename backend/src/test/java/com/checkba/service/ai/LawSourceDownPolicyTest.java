// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.PkulawChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private static String recordedPkulawText(String fixture) throws Exception {
        String raw = java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/" + fixture));
        return cn.hutool.json.JSONUtil.parseObj(raw).getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
    }

    /** 复核条目 1：本轮查过法规但没有一次查到（查无结果），回答只写「经核实」不带条号也须从严标未核实。 */
    @Test
    void notFoundLookupEnablesStrictAmbiguousForClaimWithoutArticle() throws Exception {
        String recordedNotFound = recordedPkulawText("get_article_notfound.raw");
        String longZeroResult = "【北大法宝案例检索结果】\n查询条件：违约金酌减 2026\n本次检索共返回 0 条案例。\n" + "建议调整检索词并缩小筛选范围。".repeat(30);
        assertTrue(longZeroResult.length() > 400);

        for (String emptyOut : java.util.List.of("未找到相关法条", recordedNotFound, longZeroResult)) {
            for (String claim : java.util.List.of("经核实，可以支持。", "已查证，该请求成立。", "Verified: this can be supported.")) {
                LawSourceDownPolicy p = new LawSourceDownPolicy();
                p.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, emptyOut);
                assertFalse(p.hasLawLookupSucceeded(), "查无结果不应记为查成功：" + emptyOut);
                assertNotNull(p.finalAnswerReminder(claim), "查无后写「" + claim + "」必须触发补标");
                String fallback = p.finalNotice("维持原判。");
                assertNotNull(fallback, "模型拒不补标时应由服务端兜底：" + claim);
                boolean en = !claim.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
                assertTrue(en ? fallback.toLowerCase(java.util.Locale.ROOT).contains("unverified") : fallback.contains("未核实"), fallback);
            }
        }
    }

    /** 复核条目 2：几条里只有一部分没查成时，只点名没查成的那几条，已查到的不标；全部查到的不触发。 */
    @Test
    void partialLookupFailureNamesOnlyUnverifiedArticlesAndLeavesVerifiedAlone() throws Exception {
        String recorded1082 = recordedPkulawText("get_article.raw");
        LawSourceDownPolicy zh = new LawSourceDownPolicy();
        zh.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}", true, recorded1082);
        zh.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}", false, DOWN);
        assertTrue(zh.isDown());

        // 只引用已查到的 1082 -> 不触发、不误标
        assertNull(zh.finalAnswerReminder("《民法典》第1082条规定，女方在怀孕期间男方不得提出离婚。"));
        assertNull(zh.finalNotice("《民法典》第1082条规定，女方在怀孕期间男方不得提出离婚。"));

        // 同时引用已查到的 1082 和失败的 584 -> 提醒与兜底都只点名 584，不把 1082 算进去，不再笼统写「以上涉及的法条」
        String rem = zh.finalAnswerReminder("《民法典》第1082条保护孕期女方；《民法典》第584条规定损失赔偿额应相当于违约造成的损失。");
        assertNotNull(rem);
        assertTrue(rem.contains("584"), "提醒应点名未核实的第584条：" + rem);
        assertFalse(rem.contains("1082"), "提醒不应把已查到的第1082条算进去：" + rem);
        String fallback = zh.finalNotice("维持上述回答。");
        assertNotNull(fallback);
        assertTrue(fallback.contains("未核实") && fallback.contains("584"), "兜底应点名未核实的第584条：" + fallback);
        assertFalse(fallback.contains("1082"), "兜底不能把已查到的第1082条算进去：" + fallback);
        assertFalse(fallback.contains("以上涉及的法条"), "部分失败时不能笼统写以上涉及的法条：" + fallback);

        // 英文同理：585 查到、584 失败 -> 只点名 584
        LawSourceDownPolicy en = new LawSourceDownPolicy();
        en.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", true, "《中华人民共和国民法典》第五百八十五条 当事人可以约定违约金。"); // #2924 r11 BLOCKING 1：回执带法名才算出处
        en.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}", false, DOWN);
        assertNull(en.finalAnswerReminder("Article 585 of the Civil Code allows adjustment of liquidated damages."));
        assertNotNull(en.finalAnswerReminder("Under Article 585 of the Civil Code and Article 584 of the Civil Code, damages are recoverable."));
        String enFallback = en.finalNotice("No changes.");
        assertNotNull(enFallback);
        assertTrue(enFallback.contains("584") && enFallback.toLowerCase(java.util.Locale.ROOT).contains("unverified"), enFallback);
        assertFalse(enFallback.contains("585"), "Verified Article 585 must not be named as unverified: " + enFallback);
    }

    /** 复核条目 3：法宝工具在、模型没去查也没失败却写「经核实」——有法律结论且未提用户材料时标，说用户材料或非法律结论的绝不误标。 */
    @Test
    void compromiseRuleWhenPkulawOfferedAndNeverCalled() {
        java.util.List<String> positives = java.util.List.of(
                "经核实，违约金过高可以请求法院酌减。",
                "经核实，逾期利息不得超过法定上限。",
                "经核实，该霸王免责声明自始无效。",
                "已查证，普通民事诉讼时效为三年。",
                "经查询，未签书面劳动合同满一年应当支付二倍工资。",
                "经核实，一方根本违约时守约方有权解除并要求赔偿损失。",
                "已核实，显失公平的交易属于可撤销情形，法院一般不予支持。",
                "经查证，出卖人交付不合格标的物应当承担违约责任。",
                "经核实，根据现行法律规定，主债权转让无需债务人同意。",
                "经查询，不动产纠纷属于专属管辖。",
                "经核实，违法解除劳动关系应当支付赔偿金。",
                "经核实，一般保证的保证期间为六个月。",
                "经核实，连带保证人应当承担连带责任。",
                "经核实，超过诉讼时效的债权不受法律保护。",
                "Verified: the court may reduce excessive liquidated damages.",
                "I have verified that such an exclusion of liability is void and unenforceable.",
                "I have checked and confirmed the statutory limitation period is three years.",
                "Upon verification, the non-breaching party is entitled to terminate and claim damages.",
                "Verified: under PRC law, interest above the statutory cap will not be upheld.",
                "I verified that the guarantor bears joint and several liability.");

        java.util.List<String> negatives = java.util.List.of(
                // 复核人给出的 6 条基准反例（逐字）
                "经核实合同第三条，付款期限为30日",
                "经核实，甲方名称前后一致",
                "已核对付款凭证",
                "已改好，并已核对全部12处",
                "经核实，双方约定由北京仲裁委员会仲裁",
                "经核实，判决书记载法院支持了违约金请求",
                // 自扩充正反例集里的其余反例（中英文）
                "经核实，营业执照显示法定代表人为张三。",
                "经核实，对方发送的授权委托书已加盖公章。",
                "经核实，调解书已约定分三期支付款项。",
                "经核实，仲裁裁决书驳回了申请人的全部请求。",
                "已核对全部批注并完成修订，共处理8处。",
                "经核实，收款账户与对账单完全一致。",
                "经查询，附件中的发票金额合计为120万元。",
                "基于已核对的资料回答。",
                "经核实，导出格式与排版均无误。",
                "I have verified the court judgment: the court upheld the claim for damages.",
                "Verified against the signed agreement: the parties agreed to Beijing arbitration.",
                "I checked the payment vouchers and bank statements; all 12 entries match.",
                "Done editing and verified all 12 revisions.",
                "Verified: Party A's name is consistent throughout.");

        java.util.List<String> missed = new java.util.ArrayList<>();
        for (String s : positives) {
            LawSourceDownPolicy p = new LawSourceDownPolicy();
            if (p.finalAnswerReminder(s) == null) missed.add(s);
        }
        assertEquals(java.util.List.of(), missed, "法宝在但没查且有法律结论时不应漏标");

        java.util.List<String> falseFlagged = new java.util.ArrayList<>();
        for (String s : negatives) {
            LawSourceDownPolicy p = new LawSourceDownPolicy();
            if (p.finalAnswerReminder(s) != null || p.finalNotice(s) != null) falseFlagged.add(s);
        }
        assertEquals(java.util.List.of(), falseFlagged, "核对用户材料/改稿/事实一致性不应误标");

        // 严格态（未登录 / 法源不可用）下，带「约定」「判决书」「凭证」的复核例句同样不能误标
        for (String material : java.util.List.of(
                "经核实合同第三条，付款期限为30日",
                "已核对付款凭证",
                "经核实，双方约定由北京仲裁委员会仲裁",
                "经核实，判决书记载法院支持了违约金请求")) {
            LawSourceDownPolicy strict = new LawSourceDownPolicy();
            strict.noteToolsNotOfferedNotSignedIn();
            assertNull(strict.finalAnswerReminder(material), "严格态下含材料词也不应误标：" + material);
        }
    }

    /** 正式复核报告必改 2（两句误标 + 5 个材料词）与小问题 4（7 种漏认说法），中英文、严格态与折中态全覆盖。 */
    @Test
    void formalReviewFalsePositivesAndUnrecognizedClaimPhrasings() {
        // 必改 2：无论工具在、未登录还是法源不可用，这批核对材料句均不得误标
        java.util.List<String> mustNotFlag = java.util.List.of(
                "经核对营业执照，法定代表人姓名一致。",
                "已核对全部修订，争议解决条款仍写明适用中华人民共和国法律。",
                "经核实，甲方名称前后一致",
                "已核对付款凭证",
                "经核实，注册地址与营业执照一致。",
                "After checking the business license, the legal representative's name matches.",
                "Verified all revisions; the dispute resolution clause still states PRC law governs.",
                "Verified: the registered address matches the business license.",
                "Party A's name matches the contract. Verified.");

        for (String s : mustNotFlag) {
            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            assertNull(offered.finalAnswerReminder(s), "折中态不应误标：" + s);

            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNull(notSignedIn.finalAnswerReminder(s), "未登录严格态不应误标：" + s);

            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            assertNull(down.finalAnswerReminder(s), "法源不可用严格态不应误标：" + s);
        }

        // 小问题 4：7 种原先没认出来的核实说法（中英文）在未登录/失败/未查时必须标出
        java.util.List<String> mustFlag = java.util.List.of(
                "我查证过了，违约金过高可以请求法院酌减。",
                "以上法律依据核对无误。",
                "已向法宝确认，可以支持。",
                "根据法宝检索结果，该约定无效。",
                "According to PKULaw, excessive liquidated damages may be reduced.",
                "Confirmed against the statute database that this penalty can be reduced.",
                "Excessive liquidated damages may be reduced by the court. Verified.");

        for (String s : mustFlag) {
            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNotNull(notSignedIn.finalAnswerReminder(s), "未登录时漏认说法：" + s);
            assertNotNull(notSignedIn.finalNotice("维持原回答。"), "未登录时兜底漏标：" + s);

            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            assertNotNull(offered.finalAnswerReminder(s), "法宝在未查且含法律依据/结论时漏认说法：" + s);
        }

        // 否定式不能误标
        for (String negated : java.util.List.of(
                "本轮未向法宝确认，请自行核对。",
                "This was not confirmed against the statute database.")) {
            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNull(notSignedIn.finalAnswerReminder(negated), "否定式不应误标：" + negated);
        }
    }

    /** PR #2872 复核必改：句子有法律结论时先标，不被「合同」「约定」「文件」压过；判决书记载、纯双方约定、合同付款期限仍不标；含 #2881 第585条句与 </final> 结尾 Verified.。 */
    @Test
    void legalConclusionOverridesContractWordsWhileJudgmentAndMaterialFactsStayUnflagged() {
        java.util.List<String> mustFlag = java.util.List.of(
                "已查证，合同约定的违约金过高可以调低。",
                "经核实，合同约定的违约金过高，法院会酌减。",
                "经核实，该协议约定的竞业限制期限超过两年无效。",
                "经核实，本文件约定的标准明显偏高，法院一般会调低。",
                "I have verified that the liquidated damages in the contract are excessive and the court will reduce them.",
                "Verified: the non-compete clause in this agreement exceeds two years and is void.",
                "<final>Excessive liquidated damages may be reduced by the court. Verified.</final>");

        for (String s : mustFlag) {
            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            assertNotNull(offered.finalAnswerReminder(s), "工具在未查时法律结论不能被合同/文件词压过：" + s);
            assertNotNull(offered.finalNotice("维持原回答。"), "工具在未查时兜底漏标：" + s);

            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNotNull(notSignedIn.finalAnswerReminder(s), "未登录时法律结论不能被合同/文件词压过：" + s);

            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            assertNotNull(down.finalAnswerReminder(s), "法源不可用时法律结论不能被合同/文件词压过：" + s);

            LawSourceDownPolicy notFound = new LawSourceDownPolicy();
            notFound.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, "未找到该条文");
            assertNotNull(notFound.finalAnswerReminder(s), "查无后法律结论不能被合同/文件词压过：" + s);
        }

        // 三句基准反例在所有状态下都保持不标
        for (String keepUnflagged : java.util.List.of(
                "经核实，判决书记载法院支持了违约金请求。",
                "经核实，双方约定由北京仲裁委员会仲裁。",
                "经核实合同第三条，付款期限为30日。")) {
            assertNull(new LawSourceDownPolicy().finalAnswerReminder(keepUnflagged), "工具在时不应误标：" + keepUnflagged);

            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNull(notSignedIn.finalAnswerReminder(keepUnflagged), "未登录时不应误标：" + keepUnflagged);

            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            assertNull(down.finalAnswerReminder(keepUnflagged), "法源不可用时不应误标：" + keepUnflagged);
        }

        // 0.99.1 已知漏标句：「本合同的违约金过高，对第585条的适用没有障碍。」
        String art585WithContract = "本合同的违约金过高，对第585条的适用没有障碍。";
        LawSourceDownPolicy down585 = new LawSourceDownPolicy();
        down585.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", false, DOWN);
        String rem585 = down585.finalAnswerReminder(art585WithContract);
        assertNotNull(rem585, "查询失败后该句必须标出第585条");
        assertTrue(rem585.contains("585"), rem585);
        assertEquals(java.util.List.of("第585条"), LegalSourceCheck.named(LegalSourceCheck.find(art585WithContract)));
    }

    /** 核对 0.99.1（#2881）三处问题在本分支一并防护：查无后再失败、别处偶然提到但自身失败、带条款/修改/clause的裸大条号。 */
    @Test
    void pr2881ThreeEdgeCasesAreProtected() throws Exception {
        // 1) 先查无某条，随后另一条查询失败，回答仍引用查无的那条 -> 必须标并点名查无的那条；如实说未查到不误标
        LawSourceDownPolicy a = new LawSourceDownPolicy();
        a.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, recordedPkulawText("get_article_notfound.raw"));
        a.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", false, DOWN);
        String remA = a.finalAnswerReminder("按《民法典》第9999条可以主张惩罚性赔偿。");
        assertNotNull(remA, "先查无再失败后引用查无条文必须提醒");
        assertTrue(remA.contains("9999"), remA);
        String fbA = a.finalNotice("维持原回答。");
        assertNotNull(fbA);
        assertTrue(fbA.contains("未核实") && fbA.contains("9999"), fbA);

        LawSourceDownPolicy honestNotFound = new LawSourceDownPolicy();
        honestNotFound.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, recordedPkulawText("get_article_notfound.raw"));
        assertNull(honestNotFound.finalAnswerReminder("经查询，未查到《民法典》第9999条。"));

        // 2) 某条只在别的结果里被提到，查它本身失败 -> 不能被当成查到（get_law_article 正文交叉引用 & law_search 摘要均如此）
        LawSourceDownPolicy b1 = new LawSourceDownPolicy();
        // #2924 r11 BLOCKING 1：输入补上回执里这一条的法名抬头（真实回执 get_article.raw 就带），断言不变
        b1.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}", true,
                "《中华人民共和国民法典》第五百八十四条 当事人一方不履行合同义务造成损失的，损失赔偿额应当相当于因违约所造成的损失（参见本法第五百八十五条）。");
        b1.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", false, DOWN);
        String remB1 = b1.finalAnswerReminder("按《民法典》第584条赔偿损失，按《民法典》第585条酌减违约金。");
        assertNotNull(remB1, "585 只在 584 正文里被提到且查自身失败，不能算查到");
        assertTrue(remB1.contains("585") && !remB1.contains("584"), remB1);
        String fbB1 = b1.finalNotice("维持原回答。");
        assertNotNull(fbB1);
        assertTrue(fbB1.contains("585") && !fbB1.contains("584"), fbB1);

        LawSourceDownPolicy b2 = new LawSourceDownPolicy();
        b2.noteResult("law_search", "{\"query\":\"违约金\"}", true, "相关条款摘要：参见《中华人民共和国民法典》第五百八十五条。");
        b2.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", false, DOWN);
        String remB2 = b2.finalAnswerReminder("按《民法典》第585条可以请求酌减。");
        assertNotNull(remB2, "law_search 提过但 get_law_article(585) 自身失败，必须标未核实");
        assertTrue(remB2.contains("585"), remB2);

        // 3) 查询失败后写「按第585条，违约金条款可以请求酌减」等带「条款」「修改」「合同」「clause」的大条号 -> 不能当合同条款放过
        for (String ans : java.util.List.of(
                "按第585条，违约金条款可以请求酌减。",
                "按第585条修改了违约金条款。",
                "合同里的违约金条款，按第585条可以请求酌减。",
                "Under Article 585, the liquidated damages clause in the contract can be reduced.")) {
            LawSourceDownPolicy c = new LawSourceDownPolicy();
            c.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}", false, DOWN);
            assertNotNull(c.finalAnswerReminder(ans), "裸大条号不能被当合同条款放过：" + ans);
        }
        // 对照：紧挨合同名的条款编号（哪怕>=100）及小条号合同条款仍不误标
        for (String contractClause : java.util.List.of(
                "本合同第一百二十条约定了管辖。",
                "《买卖合同》第120条约定了管辖。",
                "Article 120 of the contract sets the governing law.",
                "合同第三条约定付款期限为30日。")) {
            LawSourceDownPolicy c = new LawSourceDownPolicy();
            c.noteResult(DOWN);
            assertNull(c.finalAnswerReminder(contractClause), "明确合同条款不应误标：" + contractClause);
        }
    }

    /** PR #2872 复核（绑定 f85ae9b31f）：10 句文书+法律结论 + 3 句回归结论须全部标出，8 句纯转述合同/诉状不误标。 */
    @Test
    void documentReportingDoesNotMaskLegalConclusionsAndPureContractReportsStayUnflagged() {
        java.util.List<String> mustFlag = java.util.List.of(
                // 必改 1：10 句提到文书但另下法律结论
                "经核实，判决书认定的违约金过高，法院会酌减。",
                "经核实，判决书已过上诉期，可以申请强制执行。",
                "经核实，没有判决书也可以请求法院调低违约金。",
                "已查证，仲裁裁决书被撤销后，可以请求法院重新审理。",
                "经核实，调解书生效后对方反悔的，不予支持。",
                "经核实，判决书只约束当事人，这份担保合同仍然无效。",
                "经核实，裁定书送达前保证期间不中断，保证人不承担责任。",
                "经核实，即使判决书没有写明，迟延履行的一方也要依法加倍支付利息。",
                "I have verified that a court will reduce excessive damages even without a prior judgment.",
                "Verified: arbitral awards are enforceable within two years.",
                // 必改 2：3 句法宝正常但没去查时也须标出的结论
                "经核实，人民法院通常把违约金压到损失的百分之三十。",
                "经核实，竞业限制最长两年。",
                "I have verified that liquidated damages above 30% of the loss are excessive.");

        for (String s : mustFlag) {
            boolean en = !s.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            assertNotNull(offered.finalAnswerReminder(s), "工具在未查时必须标出：" + s);
            String fbOffered = offered.finalNotice("维持原判。");
            assertNotNull(fbOffered, "工具在未查时兜底必须标出：" + s);
            assertTrue(en ? fbOffered.toLowerCase(java.util.Locale.ROOT).contains("unverified") : fbOffered.contains("未核实"), fbOffered);

            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNotNull(notSignedIn.finalAnswerReminder(s), "未登录时必须标出：" + s);

            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            assertNotNull(down.finalAnswerReminder(s), "法源不可用时必须标出：" + s);
        }

        java.util.List<String> mustNotFlag = java.util.List.of(
                // 建议一起改：8 句只转述合同或诉状的话
                "经核实，合同第八条约定，逾期付款的一方承担违约责任。",
                "经核实，合同约定赔偿损失的上限为100万元。",
                "经核实，协议约定甲方有权要求乙方提供发票。",
                "经核实，合同写明保证期间为六个月。",
                "经核实，合同约定违约金不得超过合同总价的10%。",
                "经核实，原告在起诉状里请求法院解除合同。",
                "I have verified that the contract caps liability at $1 million.",
                "I have verified that the agreement says either party may terminate on 30 days notice.");

        for (String s : mustNotFlag) {
            assertNull(new LawSourceDownPolicy().finalAnswerReminder(s), "工具在时纯转述合同/诉状不应误标：" + s);

            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            assertNull(notSignedIn.finalAnswerReminder(s), "未登录时纯转述合同/诉状不应误标：" + s);

            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            assertNull(down.finalAnswerReminder(s), "法源不可用时纯转述合同/诉状不应误标：" + s);
        }
    }

    private static final String ARG_1082 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}";
    private static final String ARG_585 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
    private static final String TEXT_585 = "《中华人民共和国民法典》第五百八十五条 约定的违约金过分高于造成的损失的，"
            + "人民法院或者仲裁机构可以根据当事人的请求予以适当减少。";
    private static final String QUOTA = "900001 积分不足，请前往 mcp.pkulaw.com/console 充值";

    /** 有的查到、有的没查成的几种经过；每种都真查到了第1082条，违约金那条没查成。 */
    private static java.util.Map<String, LawSourceDownPolicy> partlyFailed() throws Exception {
        String found1082 = recordedPkulawText("get_article.raw");
        String notFound = recordedPkulawText("get_article_notfound.raw");
        var out = new java.util.LinkedHashMap<String, LawSourceDownPolicy>();
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        p.noteResult("get_law_article", ARG_585, true, QUOTA);
        out.put("查到后积分用完", p);
        p = new LawSourceDownPolicy();
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        p.noteResult("get_law_article", ARG_585, false, DOWN);
        out.put("查到后法源不可用", p);
        p = new LawSourceDownPolicy();
        p.noteResult("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}", true, notFound);
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        out.put("先查无后查到", p);
        p = new LawSourceDownPolicy();
        p.noteResult("law_search", "{\"query\":\"离婚限制\"}", true, recordedPkulawText("search_article.raw"));
        p.noteResult("get_law_article", ARG_585, false, DOWN);
        out.put("检索查到、单条失败", p);
        p = new LawSourceDownPolicy();
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        p.noteResult("law_search", "{\"query\":\"违约金\"}", false, DOWN);
        out.put("单条查到、检索失败", p);
        p = new LawSourceDownPolicy();
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        p.noteResult("law_search", "{\"query\":\"违约金\"}", true, "未找到相关法条");
        out.put("单条查到、检索查无", p);
        p = new LawSourceDownPolicy();
        p.noteOfferedTools(LegalTools.pkulawToolNames());
        p.noteResult("get_law_article", ARG_1082, true, found1082);
        p.noteUnavailable("get_law_article", ARG_585);
        out.put("手机端单条异常", p);
        return out;
    }

    /** dev-board#3050 在本分支的漏标 1：一条查到、另一条没查成，不带条号写「经核实」也要标；补标不听时由服务端兜底。 */
    @Test
    void oneFoundOneFailedClaimWithoutArticleIsMarked() throws Exception {
        java.util.List<String> missed = new java.util.ArrayList<>();
        for (String claim : java.util.List.of(
                "经核实，违约金过高的，可以请求法院酌减。",
                "已查证，违约金过高的，法院一般会调低。",
                "经核实，可以支持。",
                "违约金过高的，可以请求法院酌减。以上均已核实。",
                "《民法典》第1082条规定，女方怀孕期间男方不得提出离婚。经核实，违约金过高的，可以请求法院酌减。",
                "根据法宝检索结果，违约金过高可以酌减。",
                "Verified: under Chinese law, excessive liquidated damages may be reduced by a court.",
                "Excessive liquidated damages may be reduced by the court. Verified.")) {
            for (var state : partlyFailed().entrySet()) {
                LawSourceDownPolicy p = state.getValue();
                if (p.finalAnswerReminder(claim) == null) {
                    missed.add(state.getKey() + "：" + claim);
                    continue;
                }
                String fallback = p.finalNotice("以上供参考。");
                boolean en = claim.codePoints().noneMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
                if (fallback == null || !(en ? fallback.contains("Unverified") : fallback.contains("未核实"))) {
                    missed.add("兜底 " + state.getKey() + "：" + claim);
                }
            }
        }
        assertEquals(java.util.List.of(), missed, "有一条没查成时，不带条号的核实说法不应漏标");
    }

    /** 有一条没查成时说的话要属实：查到过，就不能写「没有成功完成任何法规检索」或「以上涉及的法条都未核实」。 */
    @Test
    void oneFoundOneFailedNoticeDoesNotDenyTheArticleThatWasFound() throws Exception {
        for (String claim : java.util.List.of("经核实，违约金过高的，可以请求法院酌减。",
                "Verified: under Chinese law, excessive liquidated damages may be reduced by a court.")) {
            for (var state : partlyFailed().entrySet()) {
                String reminder = state.getValue().finalAnswerReminder(claim);
                assertNotNull(reminder, state.getKey());
                String fallback = state.getValue().finalNotice("以上供参考。");
                assertNotNull(fallback, state.getKey());
                for (String said : java.util.List.of(reminder, fallback, state.getValue().mobileClaimFallbackNotice(claim))) {
                    for (String untrue : java.util.List.of("没有成功完成任何", "本轮未成功完成法规检索", "以上涉及的法条",
                            "No statute lookup succeeded", "no statute lookup succeeded", "the cited statute provisions")) {
                        assertFalse(said.contains(untrue), state.getKey() + "：" + said);
                    }
                }
            }
        }
    }

    /** 有一条没查成，但回答说的是已查到的那条、用户材料，或如实说了没查到：不标。 */
    @Test
    void oneFoundOneFailedLeavesFoundArticleMaterialsAndHonestWordingAlone() throws Exception {
        java.util.List<String> falseFlagged = new java.util.ArrayList<>();
        for (String ok : java.util.List.of(
                "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。",
                "经核实，女方怀孕期间男方不得提出离婚。依据：《民法典》第1082条。",
                "经核实，结论如下：\n《民法典》第1082条规定，女方怀孕期间男方不得提出离婚。",
                "《民法典》第1082条规定，女方怀孕期间男方不得提出离婚。以上已核实。",
                "按《民法典》第1082条，女方提出离婚的，法院可以受理。综上，经核实，孕期内只有女方起诉法院可以受理。",
                "根据法宝检索结果：\n《民法典》第1082条规定，女方怀孕期间男方不得提出离婚。",
                "Verified: under Article 1082 of the Civil Code, the husband may not file for divorce during pregnancy.",
                "经查询，第585条这次没有查到，请自行核对原文。",
                "违约金能否调低，这次没有查成，未核实。",
                "经核实合同第三条，付款期限为30日。",
                "经核实，双方约定由北京仲裁委员会仲裁。",
                "经核实，合同约定本协议自签字之日起对双方具有法律约束力。",
                "已核对付款凭证，三笔款项均已到账。")) {
            for (var state : partlyFailed().entrySet()) {
                if (state.getValue().finalAnswerReminder(ok) != null || state.getValue().finalNotice(ok) != null) {
                    falseFlagged.add(state.getKey() + "：" + ok);
                }
            }
        }
        assertEquals(java.util.List.of(), falseFlagged);
    }

    /** 两条都真查到、有原文的，怎么说「核实过」都不标。含先失败后重查成功、先搜不到后查到、失败后在官网查到原文。 */
    @Test
    void bothArticlesFoundAreNeverMarkedWhateverTheWording() throws Exception {
        String found1082 = recordedPkulawText("get_article.raw");
        java.util.List<java.util.function.Consumer<LawSourceDownPolicy>> histories = java.util.List.of(
                p -> { },
                p -> p.noteResult("get_law_article", ARG_585, false, DOWN),
                p -> p.noteResult("get_law_article", ARG_585, true, "未找到相关法条"),
                p -> p.noteResult("law_search", "{\"query\":\"违约金 酌减 2026\"}", true, "未找到相关法条"));
        java.util.List<String> falseFlagged = new java.util.ArrayList<>();
        for (String ok : java.util.List.of(
                "经核实，《民法典》第585条允许酌减过高的违约金，第1082条限制男方在女方孕期提出离婚。",
                "经核实，违约金过高的，可以请求法院酌减；女方怀孕期间男方不得提出离婚。",
                "已查证，违约金过高的，法院一般会调低。",
                "经查询，约定的违约金过高可以请求减少。",
                "这两条我都查证过了，违约金过高可以酌减，孕期内男方不得起诉离婚。",
                "根据法宝检索结果，违约金过高可以酌减。",
                "已向法宝确认，可以支持。",
                "以上法律依据核对无误。",
                "《民法典》第585条：违约金过高可以请求酌减。\n《民法典》第1082条：孕期内男方不得提出离婚。\n以上两条均已核实原文。",
                "按第585条可以请求酌减，按第1082条男方不得提出离婚，均已核实。",
                "经核实，现行法律规定违约金过分高于损失的，当事人可以请求适当减少。",
                "Verified: under Article 585 of the Civil Code, excessive liquidated damages may be reduced.",
                "Verified: under Chinese law, excessive liquidated damages may be reduced by a court.",
                "I have checked both articles: the court may reduce excessive liquidated damages.",
                "According to PKULaw, excessive liquidated damages may be reduced.",
                "Excessive liquidated damages may be reduced by the court. Verified.")) {
            for (int i = 0; i < histories.size(); i++) {
                LawSourceDownPolicy p = new LawSourceDownPolicy();
                histories.get(i).accept(p);
                p.noteResult("get_law_article", ARG_1082, true, found1082);
                p.noteResult("get_law_article", ARG_585, true, TEXT_585);
                if (p.finalAnswerReminder(ok) != null || p.finalNotice(ok) != null) falseFlagged.add(i + "：" + ok);
            }
            LawSourceDownPolicy official = new LawSourceDownPolicy();
            official.noteResult("get_law_article", ARG_1082, true, found1082);
            official.noteResult("get_law_article", ARG_585, false, DOWN);
            official.noteOfficialPageRead(TEXT_585);
            if (official.finalAnswerReminder(ok) != null || official.finalNotice(ok) != null) falseFlagged.add("官网：" + ok);
        }
        assertEquals(java.util.List.of(), falseFlagged, "两条都查到原文时不应误标");
    }

    /** dev-board#3050 在本分支的漏标 2：讲的是「约定有没有法律效力」，不能因为带「约定 / 合同」就当成在说用户材料。 */
    @Test
    void generalStatementsAboutAgreementsBeingBindingAreMarked() {
        java.util.List<String> missed = new java.util.ArrayList<>();
        for (String claim : java.util.List.of(
                "经查询，一般情形下口头约定也具有法律约束力。",
                "经核实，口头协议同样有效。",
                "已查证，口头合同也算数。",
                "经查询，电子合同与书面合同具有同等法律效力。",
                "经核实，意向书一般不具有法律约束力，合同另有约定的除外。",
                "We have confirmed after checking that oral agreements are generally enforceable.",
                "Verified: an oral agreement is legally binding.",
                "I have checked: oral contracts are valid.")) {
            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            if (offered.finalAnswerReminder(claim) == null) missed.add("没去查：" + claim);
            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            if (notSignedIn.finalAnswerReminder(claim) == null) missed.add("未登录：" + claim);
            LawSourceDownPolicy down = new LawSourceDownPolicy();
            down.noteResult(DOWN);
            if (down.finalAnswerReminder(claim) == null) missed.add("法源不可用：" + claim);
        }
        assertEquals(java.util.List.of(), missed);

        java.util.List<String> falseFlagged = new java.util.ArrayList<>();
        for (String material : java.util.List.of(
                "经核实，合同约定本协议自签字之日起对双方具有法律约束力。",
                "经核实，双方约定本备忘录不具有法律约束力。",
                "经核对，补充协议写明附件与正文具有同等法律效力。",
                "已核对合同，有效期至2027年12月31日。",
                "经核实，聊天记录里双方提到过口头约定，没有写明金额。",
                "Verified: the agreement states that it is legally binding on both parties.",
                "I have checked the contract; it is valid until December 31, 2027.",
                "已改好，并已核对全部12处，没有遗漏。",
                "已核对修订，12处都已写入文档。")) {
            LawSourceDownPolicy offered = new LawSourceDownPolicy();
            if (offered.finalAnswerReminder(material) != null) falseFlagged.add("没去查：" + material);
            LawSourceDownPolicy notSignedIn = new LawSourceDownPolicy();
            notSignedIn.noteToolsNotOfferedNotSignedIn();
            if (notSignedIn.finalAnswerReminder(material) != null) falseFlagged.add("未登录：" + material);
        }
        assertEquals(java.util.List.of(), falseFlagged, "只在说用户材料、改稿情况的不应误标");
    }
}
