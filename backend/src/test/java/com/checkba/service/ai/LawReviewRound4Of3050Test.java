// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.AppLanguageService;
import com.checkba.service.LangText;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.GatewayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PR #2924 第四轮（dev-board#3050，协调方裁决）：工具在但没查的条文也标；同一条只看第一次；
 * 能由服务端补的不让模型多跑一轮；用户自己贴的条文按「按您提供的文本」处理；花费上限说清原因。
 */
@DisplayName("#3050 第四轮：没查的条文、只看第一次、服务端兜底、用户贴的条文、花费上限原因")
class LawReviewRound4Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_1082 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}";
    // #2924 r11 BLOCKING 1：单条查询的法名取自回执里这一条的抬头（真实回执 get_article.raw 就带），输入补上抬头，断言不变
    private static final String TEXT_1082 = "《中华人民共和国民法典》第一千零八十二条 女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚；"
            + "但是，女方提出离婚或者人民法院认为确有必要受理男方离婚请求的除外。";
    private static final String PASTED_584 = "请根据下面这条分析：《民法典》第584条 当事人一方不履行合同义务或者履行合同义务不符合约定，"
            + "造成对方损失的，损失赔偿额应当相当于因违约所造成的损失，包括合同履行后可以获得的利益。";

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    private static LawSourceDownPolicy offeredNeverCalled() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        return p;
    }

    @Test
    @DisplayName("1：法规工具在、一次没查、没自称核实：带条号的引用由服务端标未核实，不多跑一轮")
    void neverCalledArticleNumberIsMarkedByTheServer() {
        String answer = "按《民法典》第584条，损失赔偿额应当相当于因违约造成的损失。";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNull(p.finalAnswerReminder(answer), "服务端能自己补，不让模型多跑一轮");
        String notice = p.finalNotice(answer);
        assertNotNull(notice, "没查的条文要标");
        assertTrue(notice.contains("584") && notice.contains("未核实"), notice);

        String en = "Under Article 584 of the Civil Code, damages equal the loss caused by the breach.";
        LawSourceDownPolicy q = offeredNeverCalled();
        assertNull(q.finalAnswerReminder(en));
        String enNotice = q.finalNotice(en);
        assertNotNull(enNotice);
        assertTrue(enNotice.contains("584") && enNotice.contains("Unverified"), enNotice);
    }

    @Test
    @DisplayName("1：引了条文原文（没写条号）也标；只写法名不标；已自标不重复")
    void neverCalledQuotedTextIsMarkedButBareLawNameIsNot() {
        String quoted = "《民法典》规定：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNull(p.finalAnswerReminder(quoted));
        String notice = p.finalNotice(quoted);
        assertNotNull(notice, "引了条文原文要标");
        assertTrue(notice.contains("民法典") && notice.contains("未核实"), notice);

        String bare = "依据《民法典》，违约方应当承担违约责任。";
        LawSourceDownPolicy b = offeredNeverCalled();
        assertNull(b.finalAnswerReminder(bare));
        assertNull(b.finalNotice(bare), "只写法名不标");

        String marked = "按《民法典》第584条（未核实），损失赔偿额应当相当于因违约造成的损失。";
        LawSourceDownPolicy m = offeredNeverCalled();
        assertNull(m.finalAnswerReminder(marked));
        assertNull(m.finalNotice(marked));
    }

    @Test
    @DisplayName("2：同一条出现几次只看第一次：第一次标了就够，点名也只点一次")
    void onlyTheFirstOccurrenceCounts() {
        String firstMarked = "《民法典》第584条（未核实）规定损失赔偿以实际损失为限。另外，《民法典》第584条还包括可得利益。";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNull(p.finalAnswerReminder(firstMarked));
        assertNull(p.finalNotice(firstMarked), "第一次已标，后面的不再要求");

        LawSourceDownPolicy down = new LawSourceDownPolicy();
        down.noteRoundOffered(OFFERED);
        down.noteResult("get_law_article", ARGS_1082, false, LegalTools.VENDOR_UNAVAILABLE_MARKER + " 法宝不可用");
        assertNull(down.finalAnswerReminder(firstMarked), "法源不可用时也只看第一次");

        String firstUnmarked = "《民法典》第584条规定损失赔偿以实际损失为限。另外，《民法典》第584条（未核实）还包括可得利益。"
                + "第五百八十四条也提到可预见规则。";
        LawSourceDownPolicy q = offeredNeverCalled();
        assertNull(q.finalAnswerReminder(firstUnmarked));
        String notice = q.finalNotice(firstUnmarked);
        assertNotNull(notice, "第一次没标就要标");
        assertEquals(1, notice.split("584", -1).length - 1, "同一条只点一次：" + notice);
    }

    @Test
    @DisplayName("3：本轮查到一条、另一条没查（没有查询失败、没自称核实）：服务端点名，不多跑一轮")
    void attemptedLookupWithoutFailureUsesTheServerNotice() {
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteResult("get_law_article", ARGS_1082, true, TEXT_1082);
        String answer = "按《民法典》第1082条，女方怀孕期间男方不得提出离婚。按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
        assertNull(p.finalAnswerReminder(answer), "服务端能补");
        String notice = p.finalNotice(answer);
        assertNotNull(notice);
        assertTrue(notice.contains("584"), notice);
        assertFalse(notice.contains("1082"), "查到的不标：" + notice);
    }

    @Test
    @DisplayName("4：用户自己贴的条文回答要写「按您提供的文本」；第八轮复核起同时标未核实")
    void userPastedArticleIsAttributedAndMarkedUnverified() {
        String answer = "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";
        LawSourceDownPolicy p = offeredNeverCalled();
        p.noteUserText(PASTED_584);
        assertNull(p.finalAnswerReminder(answer));
        String notice = p.finalNotice(answer);
        assertNotNull(notice, "要说明是按用户提供的文本");
        assertTrue(notice.contains("按您提供的文本") && notice.contains("584"), notice);
        // 第八轮复核 BLOCKING 3 起反转：分不出律师贴的是原文还是概括、主张，照标未核实
        assertTrue(notice.contains("未核实"), "用户贴的也标未核实：" + notice);

        LawSourceDownPolicy said = offeredNeverCalled();
        said.noteUserText(PASTED_584);
        String saysSo = "按您提供的文本，《民法典》第584条规定损失赔偿额应当相当于违约造成的损失。";
        assertNull(said.finalAnswerReminder(saysSo));
        // 已经写了「按您提供的文本」就不再补那一句；第八轮复核起仍标未核实
        String saidNotice = said.finalNotice(saysSo);
        assertNotNull(saidNotice);
        assertFalse(saidNotice.contains("按您提供的文本"), "已经写了就不再补：" + saidNotice);
        assertTrue(saidNotice.contains("未核实") && saidNotice.contains("584"), saidNotice);

        // 法源不可用时：另一条照标；第八轮复核起贴的那条也点名
        LawSourceDownPolicy down = new LawSourceDownPolicy();
        down.noteRoundOffered(OFFERED);
        down.noteUserText(PASTED_584);
        down.noteResult("get_law_article", ARGS_1082, false, LegalTools.VENDOR_UNAVAILABLE_MARKER + " 法宝不可用");
        String mixed = answer + "按《民法典》第585条可以请求酌减。";
        String reminder = down.finalAnswerReminder(mixed);
        assertNotNull(reminder);
        assertTrue(reminder.contains("585"), reminder);
        assertTrue(reminder.contains("584"), "贴的那条也点名：" + reminder);

        // 只问条号不是贴原文
        LawSourceDownPolicy asked = offeredNeverCalled();
        asked.noteUserText("请问《民法典》第584条是什么意思？");
        assertNull(asked.finalAnswerReminder(answer));
        String askedNotice = asked.finalNotice(answer);
        assertNotNull(askedNotice);
        assertTrue(askedNotice.contains("未核实"), askedNotice);

        // 英文
        LawSourceDownPolicy en = offeredNeverCalled();
        en.noteUserText("Please analyse this provision: Article 584 of the Civil Code: Where a party fails to perform its "
                + "contractual obligations and causes losses to the other party, the compensation shall equal the losses caused.");
        String enAnswer = "Under Article 584 of the Civil Code, compensation equals the losses caused by the breach.";
        assertNull(en.finalAnswerReminder(enAnswer));
        String enNotice = en.finalNotice(enAnswer);
        assertNotNull(enNotice);
        assertTrue(enNotice.contains("per the text you provided"), enNotice);
        // 第八轮复核 BLOCKING 3 起反转：贴的条文也标未核实
        assertTrue(enNotice.contains("Unverified") && enNotice.contains("584"), enNotice);
    }

    @Test
    @DisplayName("5（C-9）：到了花费上限没去查的条文，提醒与兜底都说原因，不说成查过没查到")
    void spendingCapSaysTheArticlesWereNotLookedUp() {
        for (boolean english : List.of(false, true)) {
            AppLanguageService app = mock(AppLanguageService.class);
            when(app.isEnglish()).thenReturn(english);
            when(app.language()).thenReturn(english ? "en-US" : "zh-CN");
            LangText.register(app);

            PkulawChannel channel = mock(PkulawChannel.class);
            when(channel.callTool(anyString(), anyString(), anyMap()))
                    .thenThrow(new GatewayException(GatewayException.Kind.BUDGET_EXCEEDED, "budget cap"));
            ToolRegistry reg = new ToolRegistry(List.of(new LegalTools(null, channel, null)),
                    new PluginService(), new ClientCapabilityService());
            reg.init();
            String args = "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
            var res = reg.execute("get_law_article", args, new ToolContext(1L, "conv-cap", 7L, null));
            assertFalse(LegalTools.isVendorUnavailable(res.output()), "保持 master：上限不是法源不可用");

            LawSourceDownPolicy p = new LawSourceDownPolicy();
            p.noteRoundOffered(OFFERED);
            p.noteResult("get_law_article", args, res.success(), res.output());
            String answer = english
                    ? "Under Article 585 of the Civil Code, the court may reduce an excessive penalty."
                    : "按《民法典》第585条，违约金过高可以请求酌减。";
            String reminder = p.finalAnswerReminder(answer);
            assertNotNull(reminder, "保持 master：仍要补标");
            assertTrue(reminder.contains(english ? "spending limit was reached, so these articles were not looked up"
                    : "已到您设的花费上限，这几条没有去查"), reminder);
            String notice = p.finalNotice(answer);
            assertNotNull(notice);
            assertTrue(notice.contains(english ? "spending limit was reached, so these articles were not looked up"
                    : "已到您设的花费上限，这几条没有去查"), notice);
            assertFalse(notice.contains(english ? "not retrieved" : "未能从权威法源查到"), "不说成查过没查到：" + notice);
            LangText.reset();
        }
    }

    @Test
    @DisplayName("3：整轮没下发法宝工具、法源没出问题：也由服务端补；没写法名的「第三条」不标")
    void neverOfferedIsMarkedByTheServerAndBareClauseNumbersAreNot() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(Set.of("extract_file_text", "write_docx"));
        String bare = "第三条的违约金过高，第 77 条以后未审。";
        assertNull(p.finalAnswerReminder(bare), "合同条款号不是法条，不多跑一轮");
        assertNull(p.finalNotice(bare));

        LawSourceDownPolicy q = new LawSourceDownPolicy();
        q.noteRoundOffered(Set.of("extract_file_text"));
        String named = "按《民法典》第585条可以酌减。";
        assertNull(q.finalAnswerReminder(named), "服务端能自己补，不让模型多跑一轮");
        String notice = q.finalNotice(named);
        assertNotNull(notice);
        assertTrue(notice.contains("585") && notice.contains("没有查询"), notice);
    }

    @Test
    @DisplayName("3：带条号的、只是没查的交给回答下方的出处提醒；引了条文原文的仍由这里补")
    void numberedNotLookedUpIsLeftToTheSourceCheck() {
        String numbered = "按《民法典》第585条可以酌减。";
        LawSourceDownPolicy p = offeredNeverCalled();
        assertNull(p.finalAnswerReminder(numbered));
        assertNull(p.finalNotice(numbered, true), "出处提醒会说，这里不再说一遍");

        LawSourceDownPolicy partly = offeredNeverCalled();
        partly.noteResult("get_law_article", ARGS_1082, true, TEXT_1082);
        String two = "《民法典》第1082条保护孕期女方；《民法典》第585条允许酌减违约金。";
        assertNull(partly.finalAnswerReminder(two), "585 只是没查，没有失败：不多跑一轮");
        assertNull(partly.finalNotice(two, true), "没查的 585 由出处提醒说");

        String quoted = "《民法典》规定：“当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。”";
        LawSourceDownPolicy q = offeredNeverCalled();
        assertNull(q.finalAnswerReminder(quoted));
        String notice = q.finalNotice(quoted, true);
        assertNotNull(notice, "出处提醒看不到没写条号的原文，这里要补");
        assertTrue(notice.contains("民法典") && notice.contains("未核实"), notice);
    }
}
