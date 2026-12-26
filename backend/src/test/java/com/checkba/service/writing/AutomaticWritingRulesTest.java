// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.writing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import java.util.*;
import static com.checkba.service.writing.WritingTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2871: the program's own checks dropped correct Chinese text before any review. */
class AutomaticWritingRulesTest {
    private static final String PLAN = "本所将于2027年1月11日与公司财务负责人开会，核对关联方往来余额。";

    private static boolean grounded(String source, String before, String text, String after) {
        Fact fact = new Fact("F1", "NARRATIVE", "", source, "", "DOCUMENT_STATES", "active-document", source);
        return AutomaticWritingProfile.grounded(new Context("auto", "项目周报", "", before, after, "", ""), List.of(fact),
                new Advice(text, "sentence", List.of("F1"), List.of("active-document"), ""));
    }

    @ParameterizedTest @ValueSource(strings = {"下一步，", "接下来，", "此外，", "另外，"})
    void aFixedLeadInDoesNotHideAnExactlySupportedClause(String leadIn) {
        assertTrue(grounded(PLAN, leadIn + "本所将于2027年1月11日", "与公司财务负责人开会，核对关联方往来余额。", ""));
        assertTrue(grounded("已完成调取。\n" + PLAN, "调取完毕。" + leadIn + "本所将于2027年1月11日", "与公司财务负责人开会，核对关联方往来余额。", ""));
    }

    @ParameterizedTest @CsvSource(delimiter = '|', value = {
            "下一步，本所将于2027年1月12日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，本所将于2028年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，闻溪科技将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，本所将于2027年1月11日 | 与公司项目负责人开会，核对关联方往来余额。",
            "下周，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "如董事会批准，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "本所下一步，将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。",
            "下一步，此外，本所将于2027年1月11日 | 与公司财务负责人开会，核对关联方往来余额。"})
    void aLeadInNeverExcusesADifferentClause(String before, String text) {
        assertFalse(grounded(PLAN, before, text, ""));
    }

    @Test void aLeadInNeverExcusesADifferentAmountOrPartyInAnObligation() {
        String source = "乙方应当于验收后支付人民币48000元。";
        assertTrue(grounded(source, "此外，乙方应当于验收后", "支付人民币48000元。", ""));
        assertFalse(grounded(source, "此外，甲方应当于验收后", "支付人民币48000元。", ""));
        assertFalse(grounded(source, "此外，乙方应当于验收后", "支付人民币58000元。", ""));
        assertFalse(grounded(source, "此外，乙方应当于验收后支付人民币58000元，即", "支付人民币48000元。", ""));
    }

    @Test void aLeadInNeverHidesAConditionInTheSource() {
        assertFalse(grounded("如董事会批准，本所将于2027年1月11日开会。", "下一步，本所将于2027年1月11日", "开会。", ""));
        assertFalse(grounded("除甲方书面同意外，乙方应当按期交付。", "此外，乙方应当", "按期交付。", ""));
        assertFalse(grounded("乙方应当支付人民币48000元，但以验收合格为前提。", "此外，乙方应当", "支付人民币48000元。", ""));
        assertFalse(grounded("乙方应当支付人民币48000元；验收不合格的除外。", "此外，乙方应当", "支付人民币48000元。", ""));
    }

    @ParameterizedTest @CsvSource(delimiter = '|', value = {
            "乙方应当于验收后支付人民币48000元。 | 此外，乙方应当于 | 验收后支付人民币 | 58000元。",
            "乙方将于本项目交付日期即2027年1月11日付款。 | 下一步，乙方将于 | 本项目交付日期即 | 2028年1月11日付款。",
            "乙方应当向本项目采购方乙公司付款。 | 另外，乙方应当 | 向本项目采购方 | 甲公司付款。",
            "乙方应当支付人民币48000元。 | 此外，乙方应当 | 支付人民币48000元 | ，但验收不合格的除外。",
            "乙方应当支付人民币48000元。 | 此外，乙方应当 | 支付人民币48000元 | ；验收不合格的除外。"})
    void aLeadInNeverExcusesTextAfterTheCursorThatContinuesTheSentence(String source, String before, String text, String after) {
        assertFalse(grounded(source, before, text, after));
    }

    @ParameterizedTest @ValueSource(strings = {"", "\n下一段。", "。下一句。"})
    void aLeadInIsFineWhenTheSentenceEndsAtTheCursor(String after) {
        assertTrue(grounded("乙方应当支付人民币48000元。", "此外，乙方应当", "支付人民币48000元", after));
    }

    // The recorded clause has no other obligation word and does not stand in the source word for word.
    @ParameterizedTest @ValueSource(strings = {
            "与公司财务负责人开会。", "拜访项目负责人。", "与技术负责人沟通，了解进展。"})
    void aRoleHolderIsNotAnObligation(String text) {
        assertTrue(grounded("本周拜访了公司的有关人员。", "本周", text, ""));
    }

    @ParameterizedTest @ValueSource(strings = {
            "由乙方负责人员培训。", "甲方负责人工费用。", "乙方财务负责人员培训。", "甲方项目负责人工费用。", "乙方财务负责人身保险费用。",
            "乙方财务负责人寿保险费用。", "甲方项目负责人力调配。", "乙方项目负责人才招聘。", "由乙方负责人。", "乙方负责人开会。",
            "乙方技术部门负责人、财、物的统筹调配。", "乙方项目负责人开会所需的全部费用。", "乙方项目负责人、财、物的调配。", "联系财务负责人",
            "乙方负责施工。", "财务负责付款。", "与财务负责人开会，由乙方负责施工。", "与财务负责人开会，费用由甲方承担。"})
    void anObligationOrAnUnclearReadingStillNeedsTheExactClause(String text) {
        assertFalse(grounded("本周讨论了培训、费用与施工安排。", "本周", text, ""));
    }

    @ParameterizedTest @ValueSource(strings = {"员培训。", "工费用。", "寿保险费用。"})
    void theTextAfterTheCursorDecidesAnUnfinishedRole(String after) {
        assertFalse(grounded("本周讨论了安排。", "本周乙方", "项目负责人", after));
        assertTrue(grounded("本周讨论了安排。", "本周联系", "项目负责人", "。"));
    }
}
