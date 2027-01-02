// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.PkulawChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PR #2924 第二轮复核的发现（dev-board#3050）：逐条判断条文有没有原文依据。
 */
@DisplayName("#3050 第二轮复核：逐条核实、短回执查无、ASK 兜底逐条、合同条款大条号")
class LawReviewRound3Of3050Test {

    private static final Set<String> OFFERED = Set.of("get_law_article", "law_search", "search_web");
    private static final String ARGS_9999 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}";
    private static final String ARGS_1082 = "{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}";
    // #2924 r11 BLOCKING 1：单条查询的法名取自回执里这一条的抬头（真实回执 get_article.raw 就带），输入补上抬头，断言不变
    private static final String TEXT_1082 = "《中华人民共和国民法典》第一千零八十二条 女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方不得提出离婚；"
            + "但是，女方提出离婚或者人民法院认为确有必要受理男方离婚请求的除外。";

    @AfterEach
    void resetLang() {
        LangText.reset();
    }

    @Test
    @DisplayName("发现 1：首行是条文标题、第二行说未找到的短回执不算查到")
    void shortReceiptWithHeadingThenNotFoundIsNotAFinding() {
        String receipt = "《中华人民共和国民法典》第9999条\n未找到该条文。";
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999, receipt), receipt);
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999, "《中华人民共和国民法典》第9999条：未找到该条文。"));
        assertNull(LegalSourceCheck.fromDatabase("get_law_article", ARGS_9999,
                "《中华人民共和国民法典》第9999条在当前法规库中未找到对应条文，请核对条号后重试。"));

        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        p.noteResult("get_law_article", ARGS_9999, true, receipt);
        String reminder = p.finalAnswerReminder("按《民法典》第9999条可以请求酌减。");
        assertNotNull(reminder, "查无的条文不能记成已核实");
        assertTrue(reminder.contains("9999"), reminder);
    }

    @Test
    @DisplayName("发现 1 反例：条文正文里偶然出现「未找到」，查到的条文不误判为查无")
    void articleBodyMentioningNotFoundStillCountsAsFound() {
        String args = "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
        // #2924 r11 BLOCKING 1：输入补上回执里这一条的法名抬头，断言不变
        String oneLine = "《中华人民共和国民法典》第五百八十五条 当事人一方违约后，对方在合理期限内未找到替代交易对手的，可以请求违约方赔偿因此增加的费用。";
        String twoLines = "《中华人民共和国民法典》第五百八十五条\n当事人一方违约后，对方在合理期限内未找到替代交易对手的，可以请求违约方赔偿因此增加的费用。";
        assertNotNull(LegalSourceCheck.fromDatabase("get_law_article", args, oneLine), oneLine);
        assertNotNull(LegalSourceCheck.fromDatabase("get_law_article", args, twoLines), twoLines);
    }

    @Test
    @DisplayName("发现 2：ASK 兜底逐条判断，一条已标未核实不放过另一条")
    void askFallbackIsPerArticle() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(Set.of("search_web"));
        String answer = "《民法典》第585条的内容已标为未核实。\n按《民法典》第9999条可以请求酌减。";
        assertNull(p.finalAnswerReminder(answer, true), "ASK 不补轮，直接兜底");
        String notice = p.finalNotice(answer);
        assertNotNull(notice, "第9999条仍未标，必须兜底");
        assertTrue(notice.contains("9999"), notice);
        assertFalse(notice.contains("585"), "已标的不重复点名：" + notice);
    }

    @Test
    @DisplayName("混合（C-4）：查到的一条不标；检索查无的一条与没查的一条都标未核实")
    void mixedFoundSearchedNoResultAndNeverLookedUp() {
        String answer = "按《民法典》第1082条，女方怀孕期间男方不得提出离婚。按《民法典》第9999条可以请求酌减。"
                + "按《民法典》第584条，损失赔偿额应当相当于违约造成的损失。";

        // 第四轮（规则 3）：没有单条查询失败、没自称核实，服务端自己补「未核实」，不让模型多跑一轮
        LawSourceDownPolicy agent = mixedLedger();
        assertNull(agent.finalAnswerReminder(answer), "服务端能补，不多跑一轮");
        String reminder = agent.finalNotice(answer);
        assertNotNull(reminder, "检索查无与没查的条文都没有原文依据");
        assertTrue(reminder.contains("9999") && reminder.contains("584"), reminder);
        assertFalse(reminder.contains("1082"), "查到原文的不标：" + reminder);

        LawSourceDownPolicy ask = mixedLedger();
        assertNull(ask.finalAnswerReminder(answer, true));
        String notice = ask.finalNotice(answer);
        assertNotNull(notice);
        assertTrue(notice.contains("9999") && notice.contains("584"), notice);
        assertFalse(notice.contains("1082"), notice);

        // 只引查到的那一条：检索查无不得把它打回未核实
        LawSourceDownPolicy onlyFound = mixedLedger();
        assertNull(onlyFound.finalAnswerReminder("按《民法典》第1082条，女方怀孕期间男方不得提出离婚。"));
        assertNull(onlyFound.finalNotice("按《民法典》第1082条，女方怀孕期间男方不得提出离婚。"));
    }

    private static LawSourceDownPolicy mixedLedger() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        p.noteResult("law_search", "{\"query\":\"民法典 第9999条 酌减\"}", true, "未找到相关法条");
        p.noteResult("get_law_article", ARGS_1082, true, TEXT_1082);
        return p;
    }

    @Test
    @DisplayName("发现 3：合同、章程、改稿里的大条号不当法条")
    void largeContractClauseNumbersAreNotStatutes() {
        for (String answer : List.of(
                "根据本合同，第一百二十条约定付款期限为30日。",
                "根据公司章程，第120条规定董事会职权。",
                "已将第120条修改为30日。")) {
            LawSourceDownPolicy strict = new LawSourceDownPolicy();
            strict.noteRoundOffered(Set.of("search_web"));
            assertNull(strict.finalAnswerReminder(answer), answer);
        }
        // 法名后面隔一个逗号仍是法条
        LawSourceDownPolicy strict = new LawSourceDownPolicy();
        strict.noteRoundOffered(Set.of("search_web"));
        // 第四轮（规则 3）：整轮没下发法宝工具、法源没出问题只是「没查」，由服务端补标，不让模型多跑一轮
        String named = "根据《民法典》，第585条规定违约金过高可以请求酌减。";
        assertNull(strict.finalAnswerReminder(named));
        String notice = strict.finalNotice(named);
        assertNotNull(notice);
        assertTrue(notice.contains("585"), notice);
    }

    @Test
    @DisplayName("发现 4：直连 MCP 空响应、响应超限也是法源不可用")
    void emptyOrOversizedMcpResponseIsUnavailable() {
        for (String upstream : List.of("Error: empty MCP response.", "Error: MCP response exceeds size limit.")) {
            PkulawChannel channel = mock(PkulawChannel.class);
            when(channel.callTool(any(), any(), any())).thenReturn(upstream);
            String out = new LegalTools(null, channel, null).get_law_article("中华人民共和国民法典", "585");
            assertTrue(LegalTools.isVendorUnavailable(out), upstream + " => " + out);
        }
    }

    @Test
    @DisplayName("发现 6：「前者 / 后者未查到」按所指的那一条豁免")
    void formerLatterNotFoundExemptsTheRightArticle() {
        LawSourceDownPolicy p = new LawSourceDownPolicy();
        p.noteRoundOffered(OFFERED);
        p.noteResult("get_law_article", ARGS_9999, true, "未找到该条文。");
        p.noteResult("get_law_article", ARGS_1082, true, TEXT_1082);
        assertNull(p.finalAnswerReminder("《民法典》第9999条与《民法典》第1082条，前者未查到。"));
        assertNull(LawReminderProbe.remind(p, "《民法典》第1082条与《民法典》第9999条，后者未查到。"));
        assertNotNull(LawReminderProbe.remind(p, "《民法典》第9999条与《民法典》第1082条，后者未查到。"),
                "后者指 1082，9999 仍未说明");
    }

    @Test
    @DisplayName("发现 7：「N处」不吞掉写着法律问题的核实宣称")
    void countWordDoesNotHideALegalClaim() {
        LawSourceDownPolicy strict = new LawSourceDownPolicy();
        strict.noteRoundOffered(Set.of("search_web"));
        assertNotNull(strict.finalAnswerReminder("经查询，全部12处法律问题的结论均不变。"));
        LawSourceDownPolicy strict2 = new LawSourceDownPolicy();
        strict2.noteRoundOffered(Set.of("search_web"));
        assertNull(strict2.finalAnswerReminder("已改好，并已核对全部12处"));
    }
}
