// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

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
        // 繁体界面里提示律师写的就是「記住：」
        assertEquals("對方財務姓周", RememberForm.words("記住：對方財務姓周"));
        assertEquals("對方財務姓周", RememberForm.words("請記住：對方財務姓周"));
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
        List<String> asked = List.of("以后给我的摘要都不要超过一页");
        assertTrue(RememberForm.owesNotSaved(asked, "好的，记下了。以后摘要都控制在一页以内。") && RememberForm.owesNotSaved(asked, "Sure, I’ll remember that."));
        assertTrue(RememberForm.owesNotSaved(asked, "长".repeat(5_000) + "已存进记忆。"));
        assertFalse(RememberForm.owesNotSaved(asked, "草稿写好了。") || RememberForm.owesNotSaved(asked, "长".repeat(1_000) + "已记住" + "长".repeat(1_000)));
    }

    /** 律师没要求留住什么、或是在问，就不看回答；回答里引别人的话也不算。 */
    @Test
    void ordinaryAnswersAreNotClaims() {
        assertFalse(RememberForm.owesNotSaved(List.of("合同什么时候到期"), "已记下您的问题，下面逐条回答。"));
        assertFalse(RememberForm.owesNotSaved(List.of("总结一下证人陈述"), "证人陈述：他记住了车牌号京A12345。"));
        assertFalse(RememberForm.owesNotSaved(List.of("你记得什么？"), "以下是我已记住的三件事：1. 客户用全称"));
        assertFalse(RememberForm.owesNotSaved(List.of("你记住了吗？"), "记住了，你之前说过客户都用全称。"));
        assertFalse(RememberForm.owesNotSaved(List.of("你记住了吗"), "记住了"));
        assertFalse(RememberForm.owesNotSaved(List.of("你記住了嗎"), "记住了"));
        assertFalse(RememberForm.owesNotSaved(Arrays.asList((String) null), "已记住。"));
        for (String quoted : List.of("对方函件写道：“我会记住你方的违约行为”。", "证人说：「已记住车牌号」。", "He wrote \"I will remember this\".")) {
            assertFalse(RememberForm.owesNotSaved(List.of("以后都用简体"), quoted), quoted);
        }
        assertFalse(RememberForm.owesNotSaved(List.of("<ask_user_answer id=\"a\">\nQuestion: 要我记住吗\nSelected:\n- 张三案\n</ask_user_answer>"), "已记住。"), "the question is the model's");
    }

    @Test
    void aRequestToKeepSomethingIsChecked() {
        assertTrue(RememberForm.owesNotSaved(List.of("以后摘要都不超过一页"), "记下了"));
        assertTrue(RememberForm.owesNotSaved(List.of("以后给我的摘要都不要超过一页"), "好的，记下了。"));
        assertTrue(RememberForm.owesNotSaved(List.of("帮我记一下，这个客户只接受邮件沟通"), "好的，已记下。"));
        assertTrue(RememberForm.owesNotSaved(List.of("每次都先写结论"), "已记住。") && RememberForm.owesNotSaved(List.of("Always use British spelling"), "I'll remember that."));
        assertTrue(RememberForm.owesNotSaved(List.of("Please remember our client is Acme", "起草催告函"), "I'll remember that."), "any message of the turn counts");
    }

    /** 律师明说要记、又没存：回答怎么说都要补这一句。 */
    @Test
    void anExplicitRequestIsAlwaysAnswered() {
        for (String answer : List.of("已按您的要求记住：客户仅接受邮件联系，不使用电话、短信、微信等其他方式。", "这条我没法自己存，请到记忆页添加。", "草稿写好了。")) {
            for (String said : List.of("帮我记一下，客户只接受邮件", "记一下：客户只接受邮件", "幫我記一下，客戶只接受郵件", "起草函，别忘了客户只收邮件")) {
                assertTrue(RememberForm.owesNotSaved(List.of(said), answer), said + answer);
            }
        }
        assertTrue(RememberForm.owesNotSaved(List.of("Please remember that the client only accepts email"), "Noted — email only."));
        assertTrue(RememberForm.owesNotSaved(List.of("Don’t forget the client only accepts email"), "OK."));
        for (String said : List.of("你记住了吗？", "还记得吗", "合同什么时候到期", "对方来函写道“请记住付款期限”，起草回函")) {
            assertFalse(RememberForm.owesNotSaved(List.of(said), "好的，草稿写好了。"), said);
        }
    }

    /** 问句形式的要求也是要求；只有打听记住了什么、记不记得住的才不补。 */
    @Test
    void aRequestInQuestionFormIsStillARequest() {
        for (String said : List.of("能帮我记一下客户只接受邮件吗？", "可以记住客户只接受邮件吗", "能不能帮我记下来，客户只接受邮件", "帮我记一下客户只接受邮件，你记住了吗？",
                "Can you remember that the client only accepts email?", "Could you note that the client only accepts email?", "Would you keep in mind that the client only accepts email?")) {
            assertTrue(RememberForm.owesNotSaved(List.of(said), "好的。"), said);
        }
        for (String said : List.of("你记住了什么？", "你记住了吗？", "你还记得客户怎么联系吗", "你能记住东西吗？", "你都記住了什麼",
                "Do you remember the hearing date?", "What do you remember?", "Can you remember things?")) {
            assertFalse(RememberForm.owesNotSaved(List.of(said), "记住了，I'll remember."), said);
        }
    }

    @Test
    void theClaimFormsThatWereMissedAreSeen() {
        for (String answer : List.of("已按您的要求记住，摘要不超过一页。", "已为您记好。", "已帮你记上了。", "我会记住的。", "I've made a note of it.", "Noted: one page.",
                "明白，我记下：摘要不超过一页。", "我来记下。", "I've noted this.", "I’ll note that.", "I'll keep this in mind.", "I'll save this.")) {
            assertTrue(RememberForm.owesNotSaved(List.of("以后摘要都不超过一页"), answer), answer);
        }
        assertFalse(RememberForm.owesNotSaved(List.of("以后摘要都不超过一页"), "好的，这份摘要写在一页以内。"));
    }
}
