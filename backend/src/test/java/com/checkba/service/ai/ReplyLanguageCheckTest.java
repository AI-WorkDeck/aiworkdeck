// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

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
    void usersWhoWriteWithHanCharactersAreNeverChecked() {
        assertFalse(ReplyLanguageCheck.needsRewrite("起草一份供货合同", "en-US", NOTE_ZH_REPLAY), "a Chinese request");
        for (String app : new String[] {"zh-CN", "zh-TW", "ja-JP", "ko-KR"})
            assertFalse(ReplyLanguageCheck.needsRewrite(REQUEST_EN, app, NOTE_ZH_REPLAY), app);
        assertFalse(ReplyLanguageCheck.needsRewrite("", "en-US", NOTE_ZH_REPLAY), "no request text to go by");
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
