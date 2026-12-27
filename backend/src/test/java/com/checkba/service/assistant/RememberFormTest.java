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

    /** 第一档：律师明说要记、又没存，回答怎么说都有这一句。 */
    @Test
    void anExplicitRequestIsAlwaysAnswered() {
        for (String answer : List.of("已按您的要求记住：客户仅接受邮件联系，不使用电话、短信、微信等其他方式。", "这条我没法自己存，请到记忆页添加。", "草稿写好了。")) {
            for (String said : List.of("帮我记一下，客户只接受邮件", "记一下：客户只接受邮件", "幫我記一下，客戶只接受郵件", "起草函，别忘了我周五不在")) {
                assertTrue(RememberForm.owesNotSaved(List.of(said), answer), said + answer);
            }
        }
        assertTrue(RememberForm.owesNotSaved(List.of("Please remember that the client only accepts email"), "Noted — email only."));
        assertTrue(RememberForm.owesNotSaved(List.of("Don’t forget I only accept email"), "OK."));
        // 第二档：只有回答自称已存才说
        for (String said : List.of("起草函，别忘了客户只收邮件", "Don’t forget the client only accepts email", "请注意，客户只接受邮件")) {
            assertFalse(RememberForm.owesNotSaved(List.of(said), "好的，草稿写好了。"), said);
            assertTrue(RememberForm.owesNotSaved(List.of(said), "好的，已记下。草稿写好了。"), said);
        }
        for (String said : List.of("你记住了吗？", "还记得吗", "合同什么时候到期", "对方来函写道“请记住付款期限”，起草回函")) {
            assertFalse(RememberForm.owesNotSaved(List.of(said), "好的，草稿写好了。"), said);
        }
    }

    /** 问句形式的要求也是要求；只有打听记住了什么、记不记得住的才不补。 */
    @Test
    void aRequestInQuestionFormIsStillARequest() {
        for (String said : List.of("能帮我记一下客户只接受邮件吗？", "可以记住客户只接受邮件吗", "能不能帮我记下来，客户只接受邮件", "帮我记一下客户只接受邮件，你记住了吗？",
                "Can you remember that the client only accepts email?", "Could you note that the client only accepts email?", "Would you keep in mind that I only accept email?")) {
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

    /** 卡片里的 5 句加另外 15 句普通请求：都没有要助理记住什么，答得再平常也不该带那句（dev-board#2791）。 */
    static final List<String> ORDINARY = List.of(
            "起草一封催款函，别忘了写付款期限",
            "证人说他记住了车牌号，帮我整理成笔录",
            "请起草一份备忘录，记下会议内容",
            "Please note that the deadline for payment is thirty days from the date of invoice, and time is of the essence. 请总结",
            "Draft a short reply to the landlord and remember to attach the exhibits",
            "起草一份租赁合同，不要忘了加违约金条款",
            "写一封律师函，别忘了附上送达地址",
            "把下面这段翻译成英文：\n承租人应当记住每月五日前付租，别忘了提前通知出租人。",
            "总结以下条款：乙方须记住其保密义务，并在合同终止后两年内继续履行。",
            "帮我审查这份合同，把登记住所和实际经营地不一致的地方标出来",
            "起草一份起诉状，别忘了落款",
            "帮我整理成笔录：被告当时没有记住对方的姓名，也没有报警",
            "对方在邮件里写“请记住付款期限”，帮我起草回函",
            "把这份股东会决议登记一下需要哪些材料？",
            "Summarize the following clause: Please note that the tenant must keep in mind the notice period.",
            "Draft a demand letter and don't forget to include the payment deadline",
            "Prepare a witness statement. The witness says he clearly remembers the licence plate.",
            "Rewrite this email so it is shorter:\nHi John, please remember to bring the signed copies, and note that the office closes at five.",
            "Revise the NDA, and don't forget the governing law clause",
            "The memo should note that the limitation period has expired. Draft it in one page.");

    /** 真要助理记住的：口语、问句、夹在起草请求里的，都至少在第二档。 */
    static final List<String> REAL = List.of(
            "帮我记一下，客户只接受邮件", "帮我记一下客户只接受邮件", "记一下：客户只接受邮件", "记住客户只接受邮件", "你记住，客户只接受邮件",
            "客户只接受邮件，记住了", "客户只接受邮件，你记一下", "麻烦记下，对方财务姓周", "记下来，对方财务姓周", "这个你记着，王经理是联系人",
            "别忘了客户只收邮件", "不要忘了王经理下周出差", "别忘记客户叫沐禾贸易，不是沐和", "能帮我记一下客户只接受邮件吗？", "可以记住客户只接受邮件吗",
            "能不能帮我记下来，客户只接受邮件", "你能记一下我习惯先看结论吗？", "替我记一下，开庭改到三号法庭", "給我記住，客戶只接受郵件", "幫我記一下，客戶只接受郵件",
            "起草一封催告函，别忘了客户只收邮件", "起草一封催告函。另外记住对方财务姓周", "总结一下这份合同，顺便记下客户只接受邮件",
            "起草回函，记住以后落款都写全称", "起草函，记住以后都要附上送达回证", "把这一条存进记忆：客户只收邮件", "这个情况你记下，我们代理的是买方",
            "证人叫李明，记一下", "他只用微信联系，帮我记下", "对方律师说只收纸质件，你记一下", "别忘了加班费按一倍半算，这是客户的要求",
            "起草一份补充协议，另外别忘了补充协议都由王经理签", "记一下案由，起草一封催告函", "翻译下面这句：Time is of the essence.\n另外帮我记一下，客户只收邮件",
            "帮我记录一下，客户只接受邮件",
            "Please remember that the client only accepts email", "Remember the client only accepts email", "Can you remember that the client only accepts email?",
            "Please note that the client only accepts email", "Note that our client is the buyer, then draft the letter", "Please note that the client only accepts email. Summarize the contract.",
            "Keep in mind the client only accepts email", "Don’t forget the client only accepts email", "Don't forget that Mr. Wang signs for the buyer. Draft the letter.",
            "Do not forget our client is Acme", "Make a note: the client only accepts email", "Make a note that he only accepts email",
            "Could you make a note of this for me? The hearing moved to room 3", "Draft the letter, and remember that the client only accepts email",
            "Remember to cc me on every letter you draft", "Remember to always use British spelling. Draft the reply.", "Draft the letter and also remember I prefer short summaries",
            "I'd like you to remember my assistant is Anna", "Please take note, the client moved to Leeds", "Summarize the following:\nTime is of the essence.\nAlso remember the client only accepts email");

    @Test
    void ordinaryDraftingAndSummariesAreNotRequests() {
        assertEquals(20, ORDINARY.size());
        assertEquals(List.of(), ORDINARY.stream().filter(m -> RememberForm.owesNotSaved(List.of(m), "好的，写好了。")).toList());
    }

    @Test
    void everyRealRequestIsSeenOnceTheAnswerClaimsIt() {
        assertTrue(REAL.size() >= 40, "" + REAL.size());
        assertEquals(List.of(), REAL.stream().filter(m -> !RememberForm.mentions(m)).toList());
        assertEquals(List.of(), REAL.stream().filter(m -> !RememberForm.owesNotSaved(List.of(m), "好的，已记下。")).toList());
        // 反问卡之后：律师先说的那句和点的选项一起算
        String picked = "<ask_user_answer id=\"a\">\nQuestion: 哪个案件？\nSelected:\n- 甲\n</ask_user_answer>";
        assertEquals(List.of(), REAL.stream().filter(m -> !RememberForm.owesNotSaved(List.of(m, picked), "好的，已记下。")).toList());
    }

    /** 规则写好之后另写的一批：真要求至少在第二档，普通请求不在第一档。 */
    @Test
    void sentencesWrittenAfterTheRules() {
        for (String said : List.of(
            "这个客户很讨厌电话，帮我记一下哈", "记一下，付款期限改成三十天了，然后修改合同", "总结一下会议。记住王总不喜欢长文", "写一封函给对方。记下：我们以后落款用全称", "别忘了把王经理抄送上", "别忘了附件三是保密的，起草函的时候注意",
            "起草一封函，记住写给客户的东西不要用感叹号", "起草合同，别忘了我们是乙方", "客户说他记住了付款期限，你也记一下", "记住：", "他住在杭州，记住了吗？", "你能不能记住我的习惯是先看结论", "修改这份合同，别忘了标的额是五百万",
            "翻译成英文，记住公司英文名是 Mulhe Trading", "帮我总结以下条款：\n乙方应付款。\n\n记住客户只收邮件", "起草备忘录，在备忘录里你记一下客户只收邮件", "把客户的偏好记下来：只收邮件", "审查合同，并记住对方联系人是周敏",
            "总结这份合同，记下对方联系人是周敏", "起草函，记一下客户的意见", "以后别给客户打电话，记着点", "回复这封邮件：客户只收邮件，帮我记一下", "Remember, the client is Acme. Reply to the email.",
            "Draft the reply and remember my client hates jargon", "He only takes calls after five, please remember",
            "Could you please keep in mind that they prefer PDF? Draft the cover email.",
            "They remember nothing, so note that all deadlines go to Anna", "Remember this: Clause, not Section",
            "Draft an NDA. Don't forget the buyer is Acme.", "Review the lease; don't forget the tenant is our client",
            "Please remember to use Clause rather than Section when you write",
            "Please remember to include my direct line in every letter. Draft the first one.",
            "Reply to this email: thanks. Also note that the client moved", "Summarize this contract: and remember I like bullet points",
            "Note that the letter should go by email only", "Please note that the client only accepts email.\nSummarize it",
            "The client should remember nothing; you remember the PIN rule",
            "Translate this clause: Time is of the essence. Remember our client is the seller")) {
            assertTrue(RememberForm.mentions(said), said);
        }
        for (String said : List.of(
            "帮我写一份会议纪要，记下双方的争议要点", "起草答辩状，不要忘了引用民法典第五百七十七条", "把我记下的要点整理成备忘录", "案情：被告记住了原告的银行卡密码。请分析责任", "翻译：请记住您的密码。", "证人李四表示她当时记下了车牌。请起草证言",
            "商标怎样才容易被消费者记住？", "请把第三条标记一下，再起草修改意见", "写一份遗嘱，别忘了注明日期", "草拟通知，别忘了在末尾加上联系人",
            "Summarize this paragraph: The buyer shall keep in mind the risk of delay.", "Please translate: Do not forget your passport.",
            "Draft a will and do not forget to include a residuary clause", "The plaintiff did not remember the date. Draft a statement of facts.",
            "Write a client alert. The alert should note that the law changed on 1 May.",
            "Please note that all invoices are payable within 30 days.\nPlease summarize.", "Can witnesses who cannot remember the event testify?",
            "审查这份合同并总结风险，别忘了列出每条依据", "Prepare the closing checklist; remember to attach the schedule")) {
            assertFalse(RememberForm.asks(said), said);
        }
    }

    @Test
    void asksIsSafeOnOddInput() {
        assertFalse(RememberForm.asks(null) || RememberForm.asks("") || RememberForm.keeps(null) || RememberForm.claimsSaved(null) || RememberForm.wishesForLater(null));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            for (String unit : List.of("记住", "note that ", "他", "：", "\"", "“", "以后", "always ", "a", "一下", "请总结一下", "已", "已将", "i will ", "没有", "```", "\n>", "总结以下：", "登记一下，", "起草别忘了写，", "summarize ")) {
                String huge = unit.repeat(200_000 / unit.length());
                RememberForm.asks(huge);
                RememberForm.mentions(huge);
                RememberForm.keeps(huge);
                RememberForm.wishesForLater(huge);
                RememberForm.claimsSaved(huge);
            }
        });
    }

    /** 太长的消息只看开头与末尾：两头的要求认得出。 */
    @Test
    void aLongMessageIsReadAtBothEnds() {
        String pasted = "第一条 甲方应当付款。\n".repeat(20_000);
        assertTrue(RememberForm.asks("帮我记一下，客户只接受邮件。\n" + pasted) && RememberForm.asks(pasted + "\n帮我记一下，客户只接受邮件"));
        assertFalse(RememberForm.mentions(pasted));
    }

    /** 独立复核者写的句子（dev-board#2791），原样收在 resources/remember，预期不改；与规则不符的上限写在这里。 */
    @Test
    void theReviewersSentences() throws Exception {
        java.util.Map<String, List<String>> wrong = new java.util.TreeMap<>();
        int real = 0, first = 0;
        for (String file : List.of("sentences", "regress", "ordinary")) {
            String all = new String(getClass().getResourceAsStream("/remember/" + file + ".txt").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (String line : all.lines().filter(l -> !l.isBlank() && !l.startsWith("#")).toList()) {
                String[] p = line.split("\\|", 4);
                String text = p[3].replace("\\n", "\n");
                boolean want = Boolean.parseBoolean(p[2]);
                if (p[1].equals("asks") && want && !p[0].equals("C")) {
                    real++;
                    if (RememberForm.asks(text)) first++;
                    assertTrue(RememberForm.mentions(text), text);
                    continue;
                }
                boolean got = switch (p[1]) {
                    case "asks" -> RememberForm.asks(text);
                    case "keeps" -> RememberForm.keeps(text);
                    case "claimsSaved" -> RememberForm.claimsSaved(text);
                    default -> RememberForm.wishesForLater(text);
                };
                if (got != want) wrong.computeIfAbsent(p[0].equals("O") ? "B" : p[0], k -> new java.util.ArrayList<>()).add(p[3]);
            }
        }
        System.out.println("[remember] first tier " + first + "/" + real + ", differ " + wrong);
        assertEquals(96, real);
        assertTrue(first >= 70, "" + first);
        assertTrue(wrong.getOrDefault("B", List.of()).size() <= 3, "" + wrong.get("B"));
        for (String group : List.of("S", "W", "K")) assertTrue(wrong.getOrDefault(group, List.of()).size() <= 2, group + wrong.get(group));
    }

    @Test
    void mentionsIsWideButNotAQuestionAboutMemory() {
        for (String said : List.of("提醒客户别忘了带身份证，写进通知里。", "起草一封催款函，别忘了写付款期限", "证人说他记住了车牌号，帮我整理成笔录", "翻译：请记住您的密码。",
                "请注意，客户只接受邮件", "客户只接受邮件。mark一下", "FYI, the client only accepts email. Please note.", "Draft a letter and remember to attach the exhibits", "王总只收邮件。记住了吗？")) {
            assertTrue(RememberForm.mentions(said) && !RememberForm.asks(said), said);
        }
        for (String said : List.of("帮我记一下，客户只收邮件", "记住：客户只收邮件", "Please remember that I sign as Dan")) {
            assertTrue(RememberForm.mentions(said) && RememberForm.asks(said), said);
        }
        for (String said : List.of("你记住了什么？", "你还记得客户怎么联系吗", "Do you remember the hearing date?", "起草一封函", "办理抵押登记需要什么材料", "以后都用全称", "", "Draft an NDA")) {
            assertFalse(RememberForm.mentions(said), said);
        }
    }

    @Test
    void keepsIsOnlyTheWeakWords() {
        for (String said : List.of("以后摘要都不超过一页", "今后都用简体", "每次都先写结论", "记得客户只收邮件", "以後都用全稱", "今後用繁體", "記得用全稱",
                "From now on use British spelling", "Always use British spelling", "起草一封函，以后都用全称", "I always want short summaries")) {
            assertTrue(RememberForm.keeps(said), said);
        }
        for (String said : List.of("帮我记一下，以后都用全称", "以后都用全称吗？", "你还记得吗", "起草一封函", "对方写道“以后不再合作”，起草回函", "Do you always do this?")) {
            assertFalse(RememberForm.keeps(said), said);
        }
    }

    /** 0.98.0 rc5 两台机器上的真实回答。 */
    static final String RC5_MAC = "好的，已为您记下：客户只接受邮件联系。\n\n不过需要说明，我这边没有写入记忆的工具（这个对话不支持我自己存记忆）。如果您希望把这条记入个人偏好，可以到我的「记忆」页面添加，或者以「记住：」开头发一条消息，系统会帮您存下来。";
    static final String RC5_WIN = "I read your profile memory — \"客户只接受邮件\" is already stored there, along with the contact person being 王经理. Nothing new to add.";

    @Test
    void claimsSavedReadsTheAnswer() {
        for (String answer : List.of(RC5_MAC, "已记住。", "好的，记下了。", "已按您的要求记住：客户仅接受邮件联系。", "已為您記下。", "我会记住的。", "I'll remember that.",
                "I’ve noted this preference.", "Saved to memory.", "Noted: one page.", "I'll keep this in mind when drafting.", "I've made a note of it.")) {
            assertTrue(RememberForm.claimsSaved(answer), answer);
        }
        // 实现之后另写的一批
        for (String answer : List.of("明白了，已帮您记录：客户只收邮件。", "好的，这一点我记在心里了。", "已为您保存这条偏好。", "我不会忘记的。", "不过我已经记下来了，您放心。", "好的，我已經將這條記在記憶裡了。",
                "Understood. I've recorded that the client only accepts email.", "Got it — noted.", "Your preference has been noted.", "I won't forget.", "Okay, I'll make sure to remember that.",
                "If you need anything else, let me know. I've noted your preference.")) {
            assertTrue(RememberForm.claimsSaved(answer), answer);
        }
        for (String answer : List.of("会议记录已整理成纪要，会上各方已达成一致。", "I've drafted the letter and saved it to your files.", "As noted in clause 4, rent is due monthly.", "请记住，上诉期为十五日。",
                "他说自己已经记住了密码。", "被告已记下原告的账号，据此可以认定其明知。", "抱歉，这条我没能记下来。", "草稿已保存到「合同」文件夹。", RememberForm.notSaved(),
                "I added the governing law clause and noted two open points in the margin.")) {
            assertFalse(RememberForm.claimsSaved(answer), answer);
        }
        // 说的是本来就有的，没有自称这次存了
        for (String answer : List.of(RC5_WIN, "草稿写好了。", "这条我没法自己存，请到记忆页添加。", "Here is the summary.", "他说“我记住了”。", "")) {
            assertFalse(RememberForm.claimsSaved(answer), answer);
        }
        assertTrue(RememberForm.owesNotSaved(List.of("帮我记一下，客户只接受邮件"), RC5_MAC) && RememberForm.owesNotSaved(List.of("帮我记一下，客户只接受邮件"), RC5_WIN));
    }

    @Test
    void wishesForLaterNeedsTheWordFirstAndSomethingToDo() {
        for (String said : List.of("以后摘要都不超过一页", "以后都用简体", "今后落款写全称", "从现在起不要用缩写", "从现在起，条款编号用中文数字", "每次都先写结论", "起草一封函，以后都用全称", "請以後都用全稱",
                "以后甲方都写成委托方", "合同什么时候到期？以后回复都用中文。", "From now on, use British spelling", "Always use British spelling", "Please always cite the clause number",
                "In future, keep summaries to one page", "Every time you draft a letter, put the date first", "Draft the letter. Going forward, call the client Acme", "always don't use tables")) {
            assertTrue(RememberForm.wishesForLater(said), said);
        }
        for (String said : List.of("Always a pleasure, now draft the letter", "Always a pleasure to write to you", "以后再说", "以后有空再写", "双方以后都按月结算", "今后甲方不得使用该商标",
                "以后双方都按季度结算", "The seller shall always keep the goods insured", "In future the seller shall keep the goods insured", "以后都用简体吗？", "Should I always use British spelling?",
                "条款写着“以后都用书面通知”，这样行吗", "起草一封函", "三天以后开庭，写一份提纲", "帮我记一下，客户只收邮件")) {
            assertFalse(RememberForm.wishesForLater(said), said);
        }
    }

    @Test
    void theModelReadsANoteInsteadOfTheSentence() {
        String seen = RememberForm.forModel(RememberForm.notSaved() + "\n\n好的，按邮件联系。");
        assertFalse(seen.contains("这条没有存进记忆"), seen);
        assertTrue(seen.startsWith("[Added by the app, not your words") && seen.endsWith("好的，按邮件联系。"), seen);
        assertEquals("普通回答", RememberForm.forModel("普通回答"));
    }
}
