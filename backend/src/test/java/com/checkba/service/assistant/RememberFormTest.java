// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class RememberFormTest {

    @Test
    void theRestOfTheFirstLineIsKeptWordForWord() {
        assertEquals("对方财务姓周", RememberForm.words("记住：对方财务姓周"));
        assertEquals("对方财务姓周", RememberForm.words("记住:对方财务姓周"));
        assertEquals("我习惯先看结论再看依据", RememberForm.words("  请记住： 我习惯先看结论再看依据"));
        assertEquals("I prefer short summaries", RememberForm.words("Remember: I prefer short summaries"));
        assertEquals("X", RememberForm.words("please remember: X"));
        assertEquals("X", RememberForm.words("REMEMBER: X"));
        assertEquals("客户只收邮件，不打电话。", RememberForm.words("记住：客户只收邮件，不打电话。\n另外起草一封催告函"));
        assertEquals(AssistantService.MAX_MEMORY, RememberForm.words("记住：" + "长".repeat(90_000)).length());
    }

    @ParameterizedTest
    @ValueSource(strings = {"帮我记一下，这个客户只接受邮件沟通", "另外记住：对方财务姓周", "记住这个", "你记住了吗", "Remember to attach the exhibits",
            "记住：", "记住：  \n对方财务姓周", "他说记住：明天开庭", "以后都用简体", ""})
    void nothingElseIsTheForm(String message) {
        assertEquals("", RememberForm.words(message), message);
    }

    @Test
    void aClaimIsLookedForOnlyAtBothEndsOfTheAnswer() {
        assertTrue(RememberForm.claimed("好的，记下了。以后摘要都控制在一页以内。") && RememberForm.claimed("Sure, I’ll remember that."));
        assertTrue(RememberForm.claimed("长".repeat(5_000) + "已存进记忆。"));
        assertFalse(RememberForm.claimed("草稿写好了。") || RememberForm.claimed("长".repeat(1_000) + "已记住" + "长".repeat(1_000)));
    }
}
