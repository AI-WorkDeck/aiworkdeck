// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 律师这条消息里有没有要求记住：有才存。 */
class RememberRequestTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "记住：客户名称一律用全称", "请记住我习惯先看结论再看依据", "帮我记一下，张三案的对接人是李助理", "这点记下来：我周五不开庭",
            "请记：对外函件用繁体", "起草一份催告函。另外记住，我不喜欢用感叹号", "别忘了我只用简体", "别忘记：客户都叫全名", "不要忘了，合同金额写大写",
            "以后都用简体回复", "以后按先结论后依据的顺序写", "今后函件一律署我的全名", "从现在起，对方名称都用全称",
            "能帮我记住我只用简体吗？", "记住客户都用全称，好吗？", "請記住客戶都用全稱", "请特别记住这一点：不写客套话",
            "请记住：「客户都用全称」",
            "Remember that I prefer short answers", "Please remember: use full party names", "Keep in mind that I don't work Fridays",
            "Note that my client is always called Acme Ltd.", "From now on use British spelling", "Going forward, put the conclusion first",
            "Don’t forget that I sign as J. Smith", "Can you remember that I prefer PDF?", "Draft the letter. Also remember my client's full name is Acme Ltd",
            "Save this to your memory: I bill in half hours"})
    void theLawyerAsks(String text) {
        assertTrue(RememberRequest.asks(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "起草一封催告函，要求对方十日内付款", "帮我起草催告函，写明付款期限", "你记得上次说的付款日吗", "还记得上次那份合同吗？", "你都记住了什么",
            "你记住的事有哪些", "我已经记下了", "我要记住这个教训", "证人记住了车牌号", "记不住就算了", "不用记住", "不用记住这些", "这个不要记下来", "别记这个",
            "对方来函写道：“请记住付款期限”", "对方说「以后都按月付款」，怎么回", "在函里写明：请记住付款期限", "提醒客户记住开庭日期", "合同里注明，双方请记住各自义务",
            "别忘了附上证据清单", "别忘了写付款期限", "请记录今天的会议内容", "以后双方都按月结算，这样写行不行", "以后每周一都给我发一份汇总",
            "这件事需要记住吗？", "函发出以后都有哪些期限？",
            "Do you remember the hearing date?", "I remember that the letter was sent", "Draft a letter and note that the payment is overdue",
            "Remember to attach the exhibits", "Don't forget to file the reply", "The witness cannot remember the date", "Don't remember this",
            "The email says \"remember that payment is due\"", "Going forward, the parties shall pay monthly", "What do you remember about me?",
            "Tell the client to remember the date", "No need to save this", "  "})
    void theLawyerDoesNotAsk(String text) {
        assertFalse(RememberRequest.asks(text), text);
    }

    @Test
    void pastedMaterialDoesNotCountButARequestInFrontOfItDoes() {
        String clause = "第一条 付款。买方应于十日内付款。请记住本条款的约定。" + "其他约定从略。".repeat(40);
        assertFalse(RememberRequest.asks(clause));
        assertFalse(RememberRequest.asks("看看这封信\n\n请记住付款期限"));
        assertFalse(RememberRequest.asks("总结一下这段：“甲方应当记住付款期限，逾期按日计息。”"));
        assertFalse(RememberRequest.asks("看一下合同.docx 里的这段\n\n第三条 请记住：逾期按日计息"));
        assertTrue(RememberRequest.asks("记住下面这几条：\n\n一、客户都用全称\n二、不写客套话"));
        assertFalse(RememberRequest.asks(null));
    }

    /** 问题卡的回答：问题是模型写的，不算；律师选的、补充的才算。 */
    @Test
    void onlyTheChosenOptionOfAQuestionCounts() {
        String q = "<ask_user_answer id=\"ask-1\">\nQuestion: 要我记住「催告函已发出」吗，请记住会一直带上\n";
        assertTrue(RememberRequest.asks(q + "Selected:\n- 记住这条\n</ask_user_answer>"));
        assertFalse(RememberRequest.asks(q + "Selected:\n- 不用记\n</ask_user_answer>"));
        assertFalse(RememberRequest.asks(q + "Selected:\n- 张三案\n</ask_user_answer>"));
        assertTrue(RememberRequest.asks(q + "Other: 记住我只用简体\n</ask_user_answer>"));
        assertTrue(RememberRequest.asks("<ask_user_answer id=\"a\">\nQuestion: Save it?\nSelected:\n- Remember this\n</ask_user_answer>"));
        assertFalse(RememberRequest.asks("<ask_user_answer id=\"a\">\nQuestion: Remember this\nSelected:\n- Don't save it\n</ask_user_answer>"));
    }

    @Test
    void aLaterMessageInTheSameTurnCanAskOrTakeItBack() {
        assertTrue(RememberRequest.in(List.of("起草催告函", "记住：客户都用全称", "语气再硬一点")));
        assertFalse(RememberRequest.in(List.of("记住：客户都用全称", "不用记了")));
        assertFalse(RememberRequest.in(Arrays.asList(null, "起草催告函")));
    }
}
