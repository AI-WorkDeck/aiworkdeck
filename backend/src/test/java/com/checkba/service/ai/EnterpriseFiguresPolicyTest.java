// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.EquityPenetration;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 企业数据路由、算式复核与否定结论收口（dev-board#1922）。用户原话改用虚构人名与公司名。 */
class EnterpriseFiguresPolicyTest {

    static final String QUESTION = "帮我看一下，林知远，逐层穿透星澜互娱公司，间接持有星澜互娱多少股权比例，乘以38亿估值，是多少";
    static final Set<String> OFFERED = Set.of("search_web", "browse_url", "qichacha_query",
            "qichacha_equity_penetration", "calculate");

    /** 实录那句话一个旧关键词都没命中，企查查与计算器都没放回。 */
    @Test
    void incidentSentencePutsBackCompanyDataAndCalculator() {
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true, true);
        Set<String> putBack = policy.categoriesPutBackFor(QUESTION);
        assertTrue(putBack.contains("enterprise-data"), putBack.toString());
        assertTrue(putBack.contains("math"), putBack.toString());
        assertTrue(policy.categoryOf("qichacha_equity_penetration").equals("enterprise-data"));
        assertTrue(policy.categoryOf("calculate").equals("math"));
    }

    @Test
    void firstWebSearchIsRedirectedToPenetrationOnce() {
        EnterpriseFiguresPolicy p = new EnterpriseFiguresPolicy();
        String blocked = p.admit("search_web", QUESTION, OFFERED);
        assertNotNull(blocked);
        assertTrue(blocked.contains("qichacha_equity_penetration"), blocked);
        assertNull(p.admit("search_web", QUESTION, OFFERED), "只拦一次");
    }

    @Test
    void noRedirectWhenRegistryNotOfferedOrNotACompanyQuestionOrAlreadyUsed() {
        assertNull(new EnterpriseFiguresPolicy().admit("search_web", QUESTION, Set.of("search_web")));
        assertNull(new EnterpriseFiguresPolicy().admit("search_web", "查一下最新的个税起征点", OFFERED));
        EnterpriseFiguresPolicy used = new EnterpriseFiguresPolicy();
        used.noteResult("qichacha_query", true, "{}");
        assertNull(used.admit("search_web", QUESTION, OFFERED));
        assertNull(new EnterpriseFiguresPolicy().admit("qichacha_query", QUESTION, OFFERED));
    }

    @Test
    void tenfoldArithmeticErrorTriggersOneCorrectiveRoundThenANotice() {
        EnterpriseFiguresPolicy p = new EnterpriseFiguresPolicy();
        String answer = "林知远间接持股约 0.0108%。计算：2.7137% × 0.983% = 0.00267%；38亿 × 0.01082% = 411.2万元。";
        String reminder = p.finalAnswerReminder(answer, QUESTION);
        assertNotNull(reminder);
        assertTrue(reminder.contains("0.0266757%"), reminder);
        assertTrue(reminder.contains("41.116万"), reminder);
        assertTrue(reminder.contains("calculate"), reminder);
        assertNull(p.finalAnswerReminder(answer, QUESTION), "每轮只提醒一次");
        String notice = p.finalNotice("更正：38亿 × 0.0348% = 1322万元");
        assertNotNull(notice);
        assertTrue(notice.contains("132.24万"), notice);
        assertNull(p.finalNotice("更正：38亿 × 0.0348% = 1322万元"), "说明只附一次");
    }

    @Test
    void correctAnswerPasses() {
        EnterpriseFiguresPolicy p = new EnterpriseFiguresPolicy();
        p.noteResult("qichacha_equity_penetration", true, EquityPenetration.COMPLETE_MARKER + "\n...");
        assertNull(p.finalAnswerReminder("合计间接持股 0.0348%：2.7137% × 0.983% = 0.026676%，"
                + "1.5% × 54.16% × 1% = 0.008124%；38亿 × 0.0348% ≈ 132.24万元。", QUESTION));
        assertNull(p.finalNotice("anything"));
    }

    @Test
    void negativeConclusionWithoutCompletePenetrationIsChallenged() {
        String zero = "经查，控股股东北京双桨咨询有限公司的股东中没有林知远，林知远未间接持有星澜互娱股权，持股比例为 0%。";
        String reminder = new EnterpriseFiguresPolicy().finalAnswerReminder(zero, QUESTION);
        assertNotNull(reminder);
        assertTrue(reminder.contains("qichacha_equity_penetration"), reminder);

        EnterpriseFiguresPolicy incomplete = new EnterpriseFiguresPolicy();
        incomplete.noteResult("qichacha_equity_penetration", true, EquityPenetration.INCOMPLETE_MARKER + "\n...");
        assertNotNull(incomplete.finalAnswerReminder("林知远不持有星澜互娱股权。", "那他有没有？"));
    }

    @Test
    void negativeConclusionIsFineWhenCoverageIsCompleteOrCaveated() {
        EnterpriseFiguresPolicy complete = new EnterpriseFiguresPolicy();
        complete.noteResult("qichacha_equity_penetration", true, EquityPenetration.COMPLETE_MARKER + "\n...");
        assertNull(complete.finalAnswerReminder("全部股东已穿透，周明川未持有星澜互娱股权（0%）。", QUESTION));
        assertNull(new EnterpriseFiguresPolicy().finalAnswerReminder(
                "已查股东中未发现周明川，但有 1.5% 股权未穿透，无法确定其是否持股。", QUESTION));
        // 不是股权问题：「未持有」是别的意思，不管
        assertNull(new EnterpriseFiguresPolicy().finalAnswerReminder("该律师未持有执业证。", "帮我核对律师信息"));
    }

    /** dev-board#2588：两条真实原文都不触发；真算错的金额照样触发，给模型的提醒写明是内部的，附给用户的说明不带内部字样。 */
    @Test
    void weekdayReasoningIsLeftAloneAndTheReminderStaysInternal() {
        String f14 = "2028 年 2 月 29 日是星期二。\n\n（以已知的 2026 年 12 月 23 日（星期三）为基准推算：到 2028 年 2 月 29 日相隔 433 天，433 ÷ 7 = 61 周余 6 天，星期三 + 6 = 星期二。）";
        assertNull(new EnterpriseFiguresPolicy().finalAnswerReminder(f14, "2028 年 2 月 29 日是星期几？"));
        assertNull(new EnterpriseFiguresPolicy().finalAnswerReminder("共 68 天，68 ÷ 7 = 9 周余 5 天，周四 + 5 = 周二。", "2028 年 2 月 29 日是星期几？"));
        EnterpriseFiguresPolicy p = new EnterpriseFiguresPolicy();
        String reminder = p.finalAnswerReminder("合计 100 × 3 = 400 元。", "算一下");
        assertTrue(reminder.contains("内部提醒，不要在回答里复述"), reminder);
        String notice = p.finalNotice("合计 100 × 3 = 400 元。");
        assertTrue(notice.contains("应为 300") && !notice.contains("系统"), notice);
    }
}
