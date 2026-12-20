// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 「将来某事发生时去做一件事」：两类将来的触发（东西进来 + 以后/每当；按时重复 + 动作），只认律师自己打的短句。 */
class StandingRequestTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "以后对方每发来新文件，先出摘要和风险清单",
            "每周一上午九点出一份本案进展",
            "From now on, whenever a new file comes in, give me a summary and a risk list first",
            "Every Friday at 5pm send me a status brief for this matter",
            "这个案子后面对方肯定还会陆续发材料过来，你帮我盯着，来了就先过一遍，把要点和风险列给我",
            "每天下午五点给我整理当天收到的材料",
            "每周一上午出本案进展",
            "开庭前 7 天备好材料清单",
            "2027 年 1 月 15 日举证期限前 3 天核查证据",
            "开庭前三天提醒我准备证据目录",
            "新合同进来时，用修订模式标出违约金和管辖风险条款的修改建议",
            "Remind me 7 days before the hearing to file the bundle"})
    void theStandingSentencesMatchAsTypedMessages(String text) {
        assertTrue(text.length() <= StandingRequest.MAX_TYPED_LENGTH, text);
        assertTrue(StandingRequest.matchesTypedMessage(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "把刚收到的这份答辩状出个摘要和风险清单",
            "以后回复我都用简体中文，不要用繁体",
            "From now on, always answer in English",
            "我每天都很忙，你帮我快点",
            "我每天出门前都会看一眼邮件",
            "这份合同有什么风险？",
            "劳动合同约定解除需提前30天通知，员工提前7天走能扣工资吗？",
            "Does the lease require 30 days' notice before termination?"})
    void ordinaryQuestionsAndPreferencesDoNotMatch(String text) {
        assertFalse(StandingRequest.matchesTypedMessage(text), text);
    }

    @Test
    void aPastedClauseNeverMatches() {
        String clause = "请看一下这条：\n\n第十二条 文件交付。Each time the lessor delivers a new document to the lessee under this "
                + "lease, whenever a new file comes in from the lessor, the lessee shall acknowledge receipt within five business days, "
                + "failing which the document shall be deemed accepted. 双方确认本条款独立有效。";
        assertTrue(clause.length() > StandingRequest.MAX_TYPED_LENGTH || clause.contains("\n\n"));
        assertFalse(StandingRequest.matchesTypedMessage(clause));
        String longOneParagraph = "each time the lessor delivers a new document, whenever a new file comes in ".repeat(4);
        assertTrue(longOneParagraph.length() > StandingRequest.MAX_TYPED_LENGTH);
        assertFalse(StandingRequest.matchesTypedMessage(longOneParagraph));
    }

    @Test
    @DisplayName("复审 8 F8-1：CRLF 空行、只含空白的空行都算分段，不匹配；单个换行（一段里折行）照常匹配")
    void crlfAndWhitespaceBlankLinesBreakParagraphs() {
        String first = "以后对方每发来新文件，先出摘要和风险清单";
        assertTrue(StandingRequest.matchesTypedMessage(first));
        assertTrue(StandingRequest.matchesTypedMessage(first + "\r\n存成新文件"), "a single CRLF is one paragraph");
        for (String sep : new String[]{"\n\n", "\r\n\r\n", "\n \n", "\r\n\t\r\n", "\r\r", "\n\u3000\n"}) {
            assertFalse(StandingRequest.matchesTypedMessage(first + sep + "第二段"), "separator " + sep.replace("\r", "\\r").replace("\n", "\\n"));
        }
    }
}
