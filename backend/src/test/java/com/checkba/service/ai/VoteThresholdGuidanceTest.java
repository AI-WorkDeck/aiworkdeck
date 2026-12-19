// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2534：股东会决议核对表决门槛，答复说「60% 未达三分之二；禾岚不投赞成，即使许知衡改变意向仍可能过不了」——
 * 60% + 10% = 70% 已超过三分之二。表决类问题要把计算器放回来，提示词要求逐个情形算合计再下结论。
 */
class VoteThresholdGuidanceTest {

    /** 拍摄实录原句（非诉第 10 集，虚构材料）。 */
    static final String EP10 = "请按《01-公司章程（节选）》《02-会议安排备忘》和《03-股东名册》起草这次临时股东会的决议，"
            + "存成一份新的 Word 文件，表决结果留空。另请核对备忘里的表决门槛和通知期限是否符合章程，写明章程条号。";

    @Test
    @DisplayName("核对表决门槛的提问放回计算器（math 类目）")
    void voteThresholdQuestionsPutTheCalculatorBack() {
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true, true);
        Set<String> zh = policy.categoriesPutBackFor(EP10);
        assertTrue(zh.contains("math"), zh.toString());
        Set<String> zh2 = policy.categoriesPutBackFor("议案一需要三分之二以上表决权，现在够不够？");
        assertTrue(zh2.contains("math"), zh2.toString());
        Set<String> en = policy.categoriesPutBackFor("Does the amendment reach the two-thirds voting threshold?");
        assertTrue(en.contains("math"), en.toString());
    }

    @Test
    @DisplayName("只提到表决权条款的审阅请求不放回计算器，不挤占编辑类目的放回名额（复审 1）")
    void clauseReviewsDoNotDisplaceEditingCategories() {
        ToolDisclosurePolicy policy = new ToolDisclosurePolicy(true, true);
        Set<String> zh = policy.categoriesPutBackFor("审查这份股东协议的表决权条款，用修订标出问题并加批注，在表格里列出期限");
        assertTrue(!zh.contains("math") && zh.contains("revision"), zh.toString());
        Set<String> en = policy.categoriesPutBackFor("Review the voting rights clause, add comments, use track changes and fix the table formatting");
        assertTrue(!en.contains("math"), en.toString());
    }

    @Test
    @DisplayName("基底提示词两版都要求：表决/比例结论逐个情形算合计，结论与算式一致")
    void basePromptAsksForScenarioSums() throws Exception {
        String zh = read("prompts/system_prompt.md");
        String en = read("prompts/system_prompt.en.md");
        assertTrue(zh.contains("逐一列出每种情形的合计") && zh.contains("40% + 20% + 10% = 70%"), "zh prompt lacks the vote-arithmetic rule");
        assertTrue(en.contains("write out the total for each scenario") && en.contains("40% + 20% + 10% = 70%"),
                "en prompt lacks the vote-arithmetic rule");
        // 写成「a + b = c」才进得了收尾的代码复算（Arithmetic.findMismatches）
        assertTrue(com.checkba.service.ai.tools.Arithmetic.findMismatches("合计 40% + 20% + 10% = 60%").size() == 1);
        assertFalse(zh.contains("期限推算") || en.contains("deadline arithmetic"), "deadlines belong to deadline_compute, not the calculator");
    }

    private static String read(String path) throws Exception {
        try (var in = VoteThresholdGuidanceTest.class.getClassLoader().getResourceAsStream(path)) {
            org.junit.jupiter.api.Assertions.assertNotNull(in, "missing resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
