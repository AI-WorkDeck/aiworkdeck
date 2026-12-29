// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2435: replayed notes from real runs, and the mixed-language legal text that must not trigger a re-run. */
class ReplyLanguageCheckTest {

    static final String REQUEST_EN = "Draft a supply contract into this blank document: PRC law, between two companies, for office furniture.";

    /** A-2255 en-US-1, master a6d1cf610, run 2 (2026-12-16): the closing note as the user saw it. */
    static final String NOTE_ZH_REPLAY = "已在空白文档中起草完成一份适用中国法的办公家具买卖合同，参照《中华人民共和国民法典》买卖合同章拟定，"
            + "含标的物及价款、质量标准、交付与验收、价款支付、双方权利义务、质量保证、违约责任、争议解决及附则共九条，并附签章栏。\n"
            + "合同中的当事人名称、规格清单、价款、定金/账期、质保期、违约金比例、管辖法院等均为待填项，请补充后使用。"
            + "附件《办公家具清单》可作为条款一部分，另行提交具体明细后我可协助补建。";

    /** The same run's English sibling (run 1): fine as it is. */
    static final String NOTE_EN_REPLAY = "The supply contract has been drafted into the blank document: a PRC-law office furniture supply "
            + "agreement between two companies, structured as 12 articles plus a quotation annex, governed by the PRC Civil Code.";

    @Test
    void theReplayedChineseNoteForAnEnglishRequestIsRewritten() {
        assertTrue(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", NOTE_ZH_REPLAY));
        assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", NOTE_EN_REPLAY));
    }

    @Test
    void englishNotesQuotingChineseLegalTextAreLeftAlone() {
        String names = "The contract between 示范精密制造有限公司 (Party A) and 样例智能设备有限公司 (Party B) is drafted under the "
                + "《中华人民共和国民法典》 (PRC Civil Code). Please fill in the price, the delivery date and the warranty period before signing.";
        assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", names), "names and a statute title");
        String clause = "I changed Article 4 to read: 「任一方违约的，应按合同总价的百分之二十向守约方支付违约金，违约金不足以弥补损失的，"
                + "守约方有权继续主张赔偿。」 This keeps the 20% rate you asked for and adds the top-up for losses above it, "
                + "which courts usually accept. Please check whether the cap fits the deal before you send it out.";
        assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", clause), "a long quoted clause inside an English note");
    }

    @Test
    void chineseRequestsAndEmptyRequestsAreNeverChecked() {
        assertFalse(ReplyLanguageCheck.needsRewrite("起草一份供货合同", "en-US", NOTE_ZH_REPLAY), "a Chinese request");
        assertFalse(ReplyLanguageCheck.needsRewrite("", "en-US", NOTE_ZH_REPLAY), "no request text to go by");
    }

    @Test
    void replyLanguageDecisionTable() {
        record Row(String message, String app, boolean rewrite) {}
        String paste = "Article 8 Payment. The Seller shall deliver the goods and the Buyer shall pay the full price "
                + "within thirty days after acceptance. Any overdue payment accrues interest at the agreed rate. "
                + "The parties shall mitigate losses and provide reasonable cooperation throughout performance.";
        String englishRequest = "What is the governing law of this contract?";
        var rows = java.util.List.of(
                new Row(REQUEST_EN, "en-US", true),
                new Row(REQUEST_EN, "zh-CN", true),
                new Row(REQUEST_EN, "zh-TW", true),
                new Row(REQUEST_EN, "ja-JP", true),
                new Row(REQUEST_EN, "ko-KR", true),
                new Row(REQUEST_EN, "de-DE", true),
                new Row(englishRequest, "zh-CN", true),
                new Row("Please explain the termination clause to me.", "zh-TW", true),
                new Row("Could you summarize the main payment obligations?", "ja-JP", true),
                new Row("Why does this agreement allow early termination?", "ko-KR", true),
                new Row("Entwirf einen Liefervertrag nach chinesischem Recht.", "de-DE", true),
                new Row("Entwirf einen Liefervertrag nach chinesischem Recht.", "zh-CN", true),
                new Row("Pouvez-vous expliquer cette clause du contrat ?", "zh-CN", true),
                new Row("This clause seems unfair to our company.", "zh-CN", true),
                new Row("Please review this agreement and answer in Chinese.", "zh-CN", false),
                new Row("Please review this agreement and answer in Chinese.", "en-US", false),
                new Row("Please summarize this clause in Mandarin.", "ja-JP", false),
                new Row("Please explain this clause. Answer in Korean.", "en-US", false),
                new Row("用中文回答\n" + paste, "en-US", false),
                new Row("日本語で回答してください", "zh-CN", false),
                new Row("Please explain this indemnity clause. 日本語で回答してください。", "en-US", false),
                new Row("한국어로 답변해 주세요", "ko-KR", false),
                new Row("Draft a Chinese-language supply agreement for two manufacturers.", "zh-CN", true),
                new Row("Draft a Chinese-language supply agreement for two manufacturers.", "en-US", true),
                new Row("Draft a supply contract under Chinese law.", "zh-CN", true),
                new Row("合同.docx", "zh-CN", false),
                new Row("Acme Global Industrial Corporation", "zh-CN", false),
                new Row("Civil Code Article 123", "ja-JP", false),
                new Row("Force majeure", "ko-KR", false),
                new Row("A7F3-9Z", "zh-CN", false),
                new Row("https://example.com/contracts/42", "zh-CN", false),
                new Row(paste, "zh-CN", false),
                new Row(paste, "ko-KR", false),
                new Row("请分析以下条款：\n" + paste, "zh-CN", false),
                new Row(paste + "\n請總結上述條款。", "zh-TW", false),
                new Row("これはどの法律に従いますか？", "en-US", false),
                new Row("이 계약의 준거법은 무엇인가요?", "de-DE", false),
                new Row("English law について", "en-US", false),
                new Row("English law 검토", "en-US", false),
                new Row("What?", "zh-CN", false),
                new Row("Explain", "zh-TW", false),
                new Row("Please analyze this clause: " + paste, "zh-CN", true),
                new Row("This is the first pasted line with enough words.\nThis is the second pasted line.", "zh-CN", false));
        for (Row row : rows) {
            assertEquals(row.rewrite(), ReplyLanguageCheck.needsRewrite(row.message(), row.app(), NOTE_ZH_REPLAY),
                    row.app() + " :: " + row.message());
        }
    }

    /** Outside zh / ja / ko interfaces nothing gets narrower than before: French or Spanish commands still count. */
    @Test
    void otherInterfacesKeepCheckingEveryLanguage() {
        for (String m : new String[] {"Rédigez un contrat de fourniture.", "Redacte un contrato de suministro.", "Contract review"})
            assertTrue(ReplyLanguageCheck.needsRewrite(m, "en-US", NOTE_ZH_REPLAY), m);
    }

    /** A wrong language name in the rewrite request would turn a French question into an English answer. */
    @Test
    void onlyAClearlyEnglishRequestIsCalledEnglish() {
        assertEquals("English", ReplyLanguageCheck.requestLanguageName("What is the governing law of this contract?"));
        for (String m : new String[] {"Pouvez-vous expliquer cette clause du contrat ?", "Entwirf einen Liefervertrag nach chinesischem Recht.",
                "Wat is de looptijd van dit contract?", "", null})
            org.junit.jupiter.api.Assertions.assertNull(ReplyLanguageCheck.requestLanguageName(m), m);
    }

    @Test
    void aRequestedChineseTranslationIsNotRewrittenButChineseLawIsNoLanguage() {
        String request = "Please translate this to Chinese: The buyer shall pay the price within thirty days after delivery and "
                + "inspection of the goods. The seller shall provide the invoice and retain proof of delivery.";
        for (String ui : new String[] {"zh-CN", "zh-TW", "ja-JP", "ko-KR", "en-US"}) {
            assertFalse(ReplyLanguageCheck.needsRewrite(request, ui, NOTE_ZH_REPLAY), ui);
            assertTrue(ReplyLanguageCheck.needsRewrite("What are the rules on termination in Chinese law?", ui, NOTE_ZH_REPLAY), ui);
            assertTrue(ReplyLanguageCheck.needsRewrite("Please explain how this is handled in Chinese courts.", ui, NOTE_ZH_REPLAY), ui);
        }
    }

    @Test
    void quotedTextDoesNotShowTheUsersLanguage() {
        String quote = "Does the Buyer have the right to terminate this agreement if the Seller fails to deliver the goods within "
                + "thirty days after receipt of the written notice, and which remedies remain available under the contract?";
        for (String ui : new String[] {"zh-CN", "zh-TW", "ja-JP", "ko-KR", "en-US"}) {
            for (String m : new String[] {"点评下这句：\n> " + quote, "点评下这句：\n" + quote, "点评下：“" + quote + "”"})
                assertFalse(ReplyLanguageCheck.needsRewrite(m, ui, NOTE_ZH_REPLAY), ui + " " + m);
        }
        org.junit.jupiter.api.Assertions.assertNull(ReplyLanguageCheck.requestLanguageName(
                "Pouvez-vous expliquer « The Buyer shall pay within thirty days » ?"));
        assertTrue(ReplyLanguageCheck.needsRewrite("What does the clause 「买方应当在三十日内付款」 mean for our client?", "zh-CN", NOTE_ZH_REPLAY),
                "an English question about a Chinese clause");
    }

    @Test
    void theLatestMessageThatShowsALanguageDecides() {
        String en = "Please summarize the termination clause.", zh = "改用中文，先给我结论。";
        assertEquals(zh, ReplyLanguageCheck.languageSource(en, java.util.List.of(zh)));
        assertEquals(en, ReplyLanguageCheck.languageSource(zh, java.util.List.of("也看一下附件", en)));
        assertEquals(zh, ReplyLanguageCheck.languageSource(zh, java.util.List.of("Annex-2.docx")), "a file name shows no language");
        assertEquals(en, ReplyLanguageCheck.languageSource(en, java.util.List.of()));
    }

    @Test
    void chineseDraftDeliveredAsTheAnswerIsNotRewritten() {
        String draft = "供货合同\n第一条 买卖双方自愿建立办公家具买卖关系，卖方应按约交付货物，买方应按约支付价款。\n"
                + "第二条 双方应配合验收，发现质量问题后及时通知对方，并按照法律规定承担相应责任。";
        String request = "Draft a Chinese-language supply agreement for two manufacturers.";
        assertFalse(ReplyLanguageCheck.needsRewrite(request, "en-US", draft), "the answer is the requested Chinese text");
        assertTrue(ReplyLanguageCheck.needsRewrite(request, "en-US", NOTE_ZH_REPLAY),
                "a Chinese closing note about that document still follows the English request");
    }

    @Test
    void japaneseAndKoreanScriptsAreCountedSeparatelyFromHanAndLatin() {
        assertArrayEquals(new int[] {2, 0, 1, 0}, ReplyLanguageCheck.count("契約を"));
        assertArrayEquals(new int[] {0, 0, 3, 0}, ReplyLanguageCheck.count("テスト"));
        assertArrayEquals(new int[] {0, 0, 0, 3}, ReplyLanguageCheck.count("계약을"));
        assertArrayEquals(new int[] {1, 1, 0, 0}, ReplyLanguageCheck.count("A类"));
    }

    @Test
    void shortHanRepliesStayBelowTheThreshold() {
        assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", "已完成，请查看文档。"), "fewer than MIN_HAN characters");
    }

    @Test
    void otherLanguagesWithoutHanAreCheckedTheSameWay() {
        assertTrue(ReplyLanguageCheck.needsRewrite("Entwirf einen Liefervertrag nach chinesischem Recht.", "de-DE", NOTE_ZH_REPLAY));
        assertTrue(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "ar-SA", NOTE_ZH_REPLAY), "app language without Han, English request");
    }

    @Test
    void theClosingNoteIsTheFinalBlockNotTheStreamedBody() {
        String streamed = "第一条 标的……（正文，已写入文档）……第十二条 附则。<final>" + NOTE_EN_REPLAY + "</final>";
        assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US", AgentOrchestrator.closingNoteText(streamed, true)),
                "a Chinese body streamed into the document with an English note");
        assertTrue(AgentOrchestrator.closingNoteText("第一条 标的……", true).isEmpty(), "streamed body without a note: nothing to judge");
        assertTrue(ReplyLanguageCheck.needsRewrite(REQUEST_EN, "en-US",
                AgentOrchestrator.closingNoteText("正文……<final>" + NOTE_ZH_REPLAY + "</final>", true)));
    }
}
