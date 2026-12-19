// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 服务端逐字核验（dev-board#2506）：全半角、空白、引号、页码、第几处出现、省略号。 */
class QuoteVerifierTest {

    @Test
    @DisplayName("全角半角标点、空白换行、引号不同也算同一句；返回原文里的那段")
    void normalisesWidthWhitespaceAndQuotes() {
        String doc = "第十二条　控制权变更\n若乙方的实际控制人发生变更，甲方有权解除本合同（无需承担责任）。";
        QuoteVerifier v = new QuoteVerifier(doc);
        QuoteVerifier.Match m = v.verify("若乙方的实际控制人发生变更, 甲方有权解除本合同(无需承担责任).");
        assertNotNull(m);
        assertEquals("若乙方的实际控制人发生变更，甲方有权解除本合同（无需承担责任）。", m.text());
        assertEquals(1, m.occurrence());
        assertNotNull(v.verify("“若乙方的实际控制人发生变更，甲方有权解除本合同”"));
        assertNotNull(new QuoteVerifier("The Supplier shall  notify\nthe Buyer of any Change of Control.")
                .verify("the supplier shall notify the buyer of any change of control"));
    }

    @Test
    @DisplayName("编出来的句子核验不过；太短的不算")
    void rejectsInventedAndTooShort() {
        QuoteVerifier v = new QuoteVerifier("本合同适用中华人民共和国法律。");
        assertNull(v.verify("本合同适用新加坡法律。"));
        assertNull(v.verify("法律"));
        assertNull(new QuoteVerifier("双方协商解决争议。").verify("本合同适用中华人民共和国法律"));
    }

    @Test
    @DisplayName("按页读的 PDF：引文给出所在页")
    void pageMapping() {
        String text = "Page one text about payment.\f" + "Page two has the governing law clause: this Agreement is governed by the laws of England.\f" + "Page three.";
        int p2 = text.indexOf("Page two");
        int p3 = text.indexOf("Page three");
        DocumentReadService.RunText rt = new DocumentReadService.RunText(text, new int[]{0, p2, p3}, text.length(), true, null, null);
        QuoteVerifier.Match m = new QuoteVerifier(text, rt).verify("this Agreement is governed by the laws of England");
        assertNotNull(m);
        assertEquals(2, m.page());
        assertEquals(3, new QuoteVerifier(text, rt).verify("Page three.").page());
    }

    @Test
    @DisplayName("同一句出现多次：occurrence 数到这一处；find 能取第 n 处")
    void occurrence() {
        String doc = "甲方应当按期付款。\n其他约定。\n甲方应当按期付款。\n";
        QuoteVerifier v = new QuoteVerifier(doc);
        assertEquals(1, v.find("甲方应当按期付款", 1).occurrence());
        QuoteVerifier.Match second = v.find("甲方应当按期付款", 2);
        assertEquals(2, second.occurrence());
        assertTrue(second.start() > doc.indexOf("其他约定"));
        assertNull(v.find("甲方应当按期付款", 3));
    }

    @Test
    @DisplayName("定位句取同一段落里最长的一截，最多 120 字")
    void locatorIsLongestParagraphPiece() {
        String doc = "短的一行\n" + "这是很长的一段条款正文，".repeat(20) + "\n结尾";
        QuoteVerifier.Match m = new QuoteVerifier(doc).verify("短的一行\n" + "这是很长的一段条款正文，".repeat(20));
        assertNotNull(m);
        assertTrue(m.locatorQuote().startsWith("这是很长的一段条款正文"));
        assertTrue(m.locatorQuote().length() <= 120);
        assertTrue(m.text().length() <= 300);
    }

    @Test
    @DisplayName("省略号略去中间：各段按顺序都找得到才算")
    void ellipsis() {
        String doc = "如乙方股权结构发生重大变化，包括但不限于控股股东变更、实际控制人变更，视为本合同项下权利义务的转让，须经甲方书面同意。";
        QuoteVerifier v = new QuoteVerifier(doc);
        assertNotNull(v.verify("如乙方股权结构发生重大变化……视为本合同项下权利义务的转让，须经甲方书面同意"));
        assertNull(v.verify("须经甲方书面同意……如乙方股权结构发生重大变化"));
    }

    @Test
    @DisplayName("passage：引文前后各取若干字")
    void passage() {
        String doc = "前文。".repeat(50) + "目标句子在这里。" + "后文。".repeat(50);
        String[] p = new QuoteVerifier(doc).passage("目标句子在这里", 1, 9, 6);
        assertEquals("前文。前文。前文。", p[0]);
        assertEquals("目标句子在这里", p[1]);
        assertEquals("。后文。后文", p[2]);
    }

    @Test
    @DisplayName("200 万字的正文配病态引文（首段到处都有、后段不存在 / 长串重复字）：几秒内结束，结果不变")
    void pathologicalQuotesFinishFast() {
        String chinese = "的".repeat(2_000_000);
        String latin = "a".repeat(2_000_000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            QuoteVerifier v = new QuoteVerifier(chinese);
            assertNull(v.find("的…ZZZZ", 1));
            assertNull(v.passage("的…ZZZZ", 1, 400, 400));
            assertNull(v.find("的的…的的…ZZZZ", 1));
            QuoteVerifier w = new QuoteVerifier(latin);
            assertNull(w.find("a".repeat(499) + "b", 1));
            assertNull(w.find("aa…" + "a".repeat(300) + "b", 1));
            // 能找到的照样找到，第几处不变
            QuoteVerifier.Match m = w.find("a".repeat(120), 10_000);
            assertNotNull(m);
            assertEquals(9_999, m.start());
            assertEquals(10_000, m.occurrence());
        });
    }

    @Test
    @DisplayName("film #8：定位句超过 120 字时不截在英文单词中间（以前停在「…prior written con」）")
    void locatorQuoteEndsOnAWord() {
        String clause = "5.1.1 Neither Party may assign or transfer any of its rights or obligations under this Agreement without the "
                + "prior written consent of the other Party, which consent shall not be unreasonably withheld or delayed.";
        QuoteVerifier v = new QuoteVerifier("5. ASSIGNMENT\n" + clause + "\n6. NOTICES\n");
        QuoteVerifier.Match m = v.verify(clause);
        assertNotNull(m);
        String loc = m.locatorQuote();
        assertTrue(loc.length() <= QuoteVerifier.LOCATOR_MAX);
        assertTrue(clause.startsWith(loc));
        char next = clause.charAt(loc.length());
        assertTrue(!Character.isLetterOrDigit(next), "locator stops mid-word: \"" + loc + "|" + clause.substring(loc.length(), loc.length() + 6) + "\"");
        // 中文截在 120 字内最后一个句末或分句处（film round 2 #16，以前照字截满、停在半句话上）
        String zh = "任何一方未经对方事先书面同意，不得将本合同项下的全部或部分权利义务转让给任何第三方；但向其关联方转让的，只需提前十日书面通知对方，"
                + "且转让方应对受让方的履约承担连带责任。双方另有书面约定的除外，本条在合同终止后继续有效，对双方的承继者同样具有约束力。";
        QuoteVerifier.Match z = new QuoteVerifier(zh).verify(zh);
        assertTrue(z.locatorQuote().length() <= QuoteVerifier.LOCATOR_MAX);
        assertTrue(z.locatorQuote().endsWith("。"), z.locatorQuote());
    }

    @Test
    @DisplayName("film round 2 #16：PDF 折行不把定位句截在半句话上（「…但违约金总额不超」）；超长引文截在句末或分句处")
    void quotesEndAtASentenceOrClauseBoundary() {
        String p1 = "第一页\n";
        String clause = "甲方逾期付款的，每逾期一日，应按逾期金额的万分之三向乙方支付违约金，但违约金总额不超\n过逾期金额的百分之十。\n第八条 其他。";
        String text = p1 + "\f" + "第七条 违约责任\n" + clause;
        DocumentReadService.RunText rt = new DocumentReadService.RunText(text, new int[]{0, p1.length() + 1}, text.length(), true, null, null);
        QuoteVerifier.Match m = new QuoteVerifier(text, rt).verify("甲方逾期付款的，每逾期一日，应按逾期金额的万分之三向乙方支付违约金，但违约金总额不超过逾期金额的百分之十。");
        assertNotNull(m);
        assertEquals("甲方逾期付款的，每逾期一日，应按逾期金额的万分之三向乙方支付违约金，但违约金总额不超过逾期金额的百分之十。", m.locatorQuote());
        assertEquals(2, m.page());
        // 定位句仍能在原文里找回同一处
        assertNotNull(new QuoteVerifier(text, rt).find(m.locatorQuote(), m.occurrence()));
        // 英文折行接成一个空格
        String en = "8.1 The Customer shall pay interest on late payments at 1.5% per\nmonth, capped at ten per cent.\n8.2 Other.";
        DocumentReadService.RunText ert = new DocumentReadService.RunText(en, new int[]{0}, en.length(), true, null, null);
        assertEquals("The Customer shall pay interest on late payments at 1.5% per month, capped at ten per cent.",
                new QuoteVerifier(en, ert).verify("The Customer shall pay interest on late payments at 1.5% per month, capped at ten per cent.").locatorQuote());
        // Word 的换行是真分段：照旧按段取
        assertEquals("第七条 违约责任", new QuoteVerifier("第七条 违约责任\n第八条 争议").verify("第七条 违约责任 第八条 争议").locatorQuote().substring(0, 8));

        // 超长：截在最后一个句末/分句处，不停在半个词组上
        String sentence = "乙方应按照甲方要求的规格、数量和交付时间提供货物，并对货物质量承担保证责任。";
        String longText = sentence.repeat(8) + "但违约金总额不超过逾期金额的百分之十";
        String q = new QuoteVerifier(longText).verify(longText).text();
        assertTrue(q.length() <= QuoteVerifier.QUOTE_MAX, "capped: " + q.length());
        assertTrue(q.endsWith("。") || q.endsWith("，"), "ends at a boundary: " + q.substring(q.length() - 10));
        String loc = QuoteVerifier.cutAtBoundary("x".repeat(70) + "，" + "甲方逾期付款的违约金总额不超过逾期金额的百分之十但不包括另行约定的赔偿金额以及其他费用" + "y".repeat(30), 120);
        assertTrue(loc.endsWith("，"), loc);
    }
}
