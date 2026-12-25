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
            "以后都用简体回复", "以后给我的摘要都不要超过一页", "今后都用繁体", "每次都先给结论", "Always put the conclusion first", "以后按先结论后依据的顺序写", "今后函件一律署我的全名", "从现在起，对方名称都用全称",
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
            "别忘了附上证据清单", "别忘了写付款期限", "请记录今天的会议内容", "請記錄今天的會議內容", "請幫我記錄一下會議", "對方記住了", "对方函件内容如下：记住，你方须于十日内付款", "对方函件内容如下：\n记住，你方须于十日内付款",
            "他来电说：以后都按月付款", "The email says: remember that payment is due", "以后双方都按月结算，这样写行不行", "以后每周一都给我发一份汇总", "对方拖了三次，每次都说下周付", "他每次都迟到", "每次收到新文件都给我出摘要",
            "这件事需要记住吗？", "函发出以后都有哪些期限？",
            "Do you remember the hearing date?", "I remember that the letter was sent", "Draft a letter and note that the payment is overdue",
            "Remember to attach the exhibits", "Don't forget to file the reply", "The witness cannot remember the date", "Don't remember this",
            "The email says \"remember that payment is due\"", "Going forward, the parties shall pay monthly", "What do you remember about me?",
            "Tell the client to remember the date", "No need to save this", "  "})
    void theLawyerDoesNotAsk(String text) {
        assertFalse(RememberRequest.asks(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"好的，记下了。以后给你的摘要都控制在一页以内。", "好的，已记下：这个客户只接受邮件沟通。", "已记住，客户都用全称。", "我记住了。",
            "这条已存入记忆。", "我会记住你的习惯。", "I'll remember that you prefer PDF.", "I’ve saved this preference to memory.", "I've now remembered it.",
            "Remembered: full party names only."})
    void theAnswerClaimsToHaveRemembered(String answer) {
        assertTrue(RememberRequest.claimsSaved("以后都用简体", answer), answer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"催告函草稿写好了，请核对付款期限。", "记下了，我现在就改第三条。", "证人记住了车牌号。", "这条没有存，可以到「记忆」页添加。", "对方回函写道：“我方已记住。”",
            "付款情况已经记录在案。", "I've saved the draft as a new file.", "It was not saved to memory.", "As noted. The clause is void.", "I'll remember to check the annex.",
            "The witness remembered that the door was open.", "I have noted the deadline in the letter.", ""})
    void anOrdinaryAnswerClaimsNothing(String answer) {
        assertFalse(RememberRequest.claimsSaved("起草一封催告函", answer), answer);
    }

    @Test
    void sayingWhatIsAlreadyRememberedIsNotAClaim() {
        assertFalse(RememberRequest.claimsSaved("你都记住了什么？", "我记住了：客户都用全称。"));
        assertFalse(RememberRequest.claimsSaved("What do you remember?", "I have remembered your spelling preference."));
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

    private static final String MATTER = "汀舟文化商铺租赁案";

    private static String next(String lead, String message, String... matters) {
        RememberRequest.Save save = RememberRequest.next(Arrays.asList(lead, message), java.util.Set.of(), List.of(matters));
        return save == null ? null : save.text();
    }

    private static String pick(String option) {
        return "<ask_user_answer id=\"a\">\nQuestion: 哪个客户？\nSelected:\n- " + option + "\n</ask_user_answer>";
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "另外记住：对方财务姓周|对方财务姓周", "帮我起草催告函，另外记住对方财务姓周|对方财务姓周", "记住：我习惯先看结论再看依据|我习惯先看结论再看依据",
            "以后给我的摘要都不要超过一页|以后给我的摘要都不要超过一页", "帮我记一下，这个客户只接受邮件沟通|这个客户只接受邮件沟通", "能帮我记住我只用简体吗？|我只用简体",
            "客户都用全称，请记住。|客户都用全称", "請記住張三要用全稱|張三要用全稱", "请记住：「客户都用全称」|客户都用全称",
            "记住：客户用全称；函件用繁体。帮我起草函。|客户用全称；函件用繁体", "记住客户用全称。另外记住函件用繁体。|客户用全称；函件用繁体",
            "记住下面这几条：1. 客户用全称；2. 不写客套话。|1. 客户用全称；2. 不写客套话",
            "Remember that I prefer short summaries|I prefer short summaries", "From now on use British spelling|From now on use British spelling",
            "Please draft the letter and remember that their accountant is Ms Zhou|their accountant is Ms Zhou",
            "Please remember: their accountant is Ms. Zhou.|their accountant is Ms. Zhou"})
    void theLawyersOwnWordsAreStored(String message, String stored) {
        assertEquals(stored, next(null, message));
    }

    @ParameterizedTest
    @ValueSource(strings = {"记住这个", "记住这条", "记住上面的结论", "帮我记住", "起草函，记住这条", "remember this", "Please remember this."})
    void nothingIsStoredWhenItIsNotClearWhat(String message) {
        assertEquals("", next(null, message), message);
    }

    @Test
    void theMatterIsOnlyTheOneTheLawyerNamedOrPicked() {
        String ask = "帮我记一下，这个客户只接受邮件沟通";
        assertEquals(MATTER + "：这个客户只接受邮件沟通", next(ask, pick(MATTER), MATTER, "张三案"));
        assertEquals("这个客户只接受邮件沟通，王总", next(ask, pick("王总"), MATTER));
        assertNull(next(ask, pick("不用记"), MATTER));
        assertEquals("", next("起草一封催告函", pick("记住这条"), MATTER));
        assertNull(next("起草一封催告函", pick(MATTER), MATTER));
        assertEquals(MATTER + "：对方财务姓周", next(null, "帮我起草" + MATTER + "的催告函，另外记住对方财务姓周", MATTER, "张三案"));
        assertEquals("对方财务姓周", next(null, "比较" + MATTER + "和张三案，另外记住对方财务姓周", MATTER, "张三案"), "two matters named: no guess");
        // 中途插话：案件在这一轮前面点过名；律师本人的习惯不归到案件上
        assertEquals(MATTER + "：对方财务姓周", RememberRequest.next(Arrays.asList(null, "起草" + MATTER + "的催告函", "另外记住：对方财务姓周"), java.util.Set.of(), List.of(MATTER)).text());
        assertEquals("我不用感叹号", RememberRequest.next(Arrays.asList(null, "起草" + MATTER + "的催告函", "记住我不用感叹号"), java.util.Set.of(), List.of(MATTER)).text());
    }

    @Test
    void eachRequestIsStoredOnceAndListsAreKeptUpToTheLimit() {
        List<String> said = Arrays.asList(null, "记住：客户用全称", "再记住：函件用繁体");
        assertEquals("客户用全称", RememberRequest.next(said, java.util.Set.of(), List.of()).text());
        assertEquals("函件用繁体", RememberRequest.next(said, java.util.Set.of(1), List.of()).text());
        assertNull(RememberRequest.next(said, java.util.Set.of(1, 2), List.of()));
        assertEquals("1. 客户用全称\n2. 不写客套话", next(null, "记住下面这几条：\n1. 客户用全称\n2. 不写客套话"));
        String longest = next(null, "记住：" + "长".repeat(600));
        assertTrue(longest.length() == AssistantService.MAX_MEMORY);
    }

    /** 超过上限停在句子边界；附件标记、问题卡外壳不进记忆。 */
    @Test
    void onlyWholeSentencesOfTheLawyerAreStored() {
        String line = "客户的名称一律写工商登记的全称，不写简称";
        String kept = next(null, "记住下面这几条：\n" + (line + "。\n").repeat(40));
        assertTrue(kept.length() <= AssistantService.MAX_MEMORY && kept.endsWith("不写简称"), kept);
        String mark = " @{\"fileId\":\"12\",\"name\":\"起诉状.docx\"} ";
        assertEquals("对方财务姓周", next(null, "看一下" + mark + "，另外记住" + mark + "对方财务姓周"));
        assertEquals("客户 只收邮件", next(null, "记住：客户" + mark + "只收邮件"));
        String card = next("帮我记一下，这个客户只接受邮件沟通", pick("王总"));
        assertFalse(card.contains("ask_user") || card.contains("Question") || card.contains("Selected"), card);
    }

    /** 引出这张卡的那条要求记住：选项怎么写都算同意，只有拒绝的不存。 */
    @ParameterizedTest
    @ValueSource(strings = {"记住这条", "保存这条", "是", "好的", "Yes", "Yes, save it", "Save it", "Remember this"})
    void anyWordingOfYesOnTheCardKeepsTheRequest(String option) {
        assertEquals("这个客户只接受邮件沟通", next("帮我记一下，这个客户只接受邮件沟通", pick(option)));
        assertTrue(RememberRequest.in(Arrays.asList("帮我记一下，这个客户只接受邮件沟通", pick(option))));
        String unasked = next("起草一封催告函", pick(option));
        assertTrue(unasked == null || unasked.isEmpty(), "the card itself is not a request");
    }

    @ParameterizedTest
    @ValueSource(strings = {"不用记", "不保存", "不用了", "取消", "算了", "No", "Don't save it", "Don’t save", "Cancel"})
    void decliningOnTheCardSavesNothing(String option) {
        assertNull(next("帮我记一下，这个客户只接受邮件沟通", pick(option)));
        assertFalse(RememberRequest.in(Arrays.asList("帮我记一下，这个客户只接受邮件沟通", pick(option))));
    }

    /** 粘贴几万字也不拖住这一轮：先截短再匹配。 */
    @Test
    void longInputTakesNoTime() {
        List<String> inputs = List.of("以后，".repeat(30_000), "吗" + " ".repeat(50_000) + "x", "“".repeat(90_000), "<".repeat(90_000), "\n".repeat(50_000) + "x",
                "a\n".repeat(45_000), "记住：" + "下面".repeat(45_000), "@{\"fileId\":".repeat(9_000), "<ask_user_answer".repeat(6_000), "Remembered ".repeat(9_000),
                "I've saved ".repeat(9_000), "From now on, ".repeat(8_000), "对方说".repeat(30_000), "please remember ".repeat(6_000), "记住了 ".repeat(30_000));
        long start = System.nanoTime();
        for (String s : inputs) {
            RememberRequest.in(List.of(s, s));
            RememberRequest.next(Arrays.asList(s, pick(s)), java.util.Set.of(), List.of(MATTER));
            RememberRequest.claimsSaved(s, s);
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(ms < 3_000, ms + " ms for " + inputs.size() + " inputs");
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
