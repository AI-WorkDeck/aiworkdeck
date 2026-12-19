// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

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
    @DisplayName("基底提示词两版都要求：表决/比例结论逐个情形算合计，结论与算式一致")
    void basePromptAsksForScenarioSums() throws Exception {
        String zh = read("prompts/system_prompt.md");
        String en = read("prompts/system_prompt.en.md");
        assertTrue(zh.contains("逐一列出每种情形的合计"), "zh prompt lacks the vote-arithmetic rule");
        assertTrue(en.contains("write out the total for each scenario"), "en prompt lacks the vote-arithmetic rule");
    }

    private static String read(String path) throws Exception {
        try (var in = VoteThresholdGuidanceTest.class.getClassLoader().getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
