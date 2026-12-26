// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 只标注的审查收尾：只说文档里真有的批注（dev-board#2826）。 */
class ReviewClosingTest {

    private static ReviewSecondPass pass() {
        return ReviewSecondPass.of(from -> "{\"text\":\"第一条 价款\\n1.1 乙方应付100万元。\\n第二条 交付\\n甲方迟延不承担责任。\\n附件一 清单\\n设备两台。\"}");
    }

    private static Map<String, Object> item(String anchor, String comment) {
        return Map.of("anchorText", anchor, "comment", comment);
    }

    @Test
    @DisplayName("回执说写了、文档里读不到的：不算写了")
    void onlyWhatIsReallyThere() {
        ReviewSecondPass pass = pass();
        pass.note(pass.wrote, item("乙方应付100万元", "【付款】先付全款。应分期。"), 3);
        pass.note(pass.wrote, item("甲方迟延不承担责任", "【交付】迟延没有后果。应补上。"), 2);
        String said = ReviewClosing.compose(List.of(ReviewClosing.result(pass, ReviewClosing.contents("{\"comments\":[{\"content\":\"【付款】先付全款。\\n应分期。\"}]}"))), true, "");
        assertTrue(said.contains("写了 1 条批注，正文没有改动"), said);
        assertTrue(said.contains("**第1.1条｜付款**：先付全款。"), said);
        assertTrue(said.indexOf("迟延没有后果") > said.indexOf("没能确认"), said);
    }

    @Test
    @DisplayName("没写成的单列；补发写成了就从里面去掉")
    void missingAndResent() {
        ReviewSecondPass pass = pass();
        pass.note(pass.missing, item("没有这句", "【交付】迟延没有后果。"), 3);
        pass.note(pass.missing, item("也没有这句", "【担保】没有担保。"), 2);
        pass.note(pass.wrote, item("甲方迟延不承担责任", "【交付】甲方迟延交付没有任何后果。"), null);
        assertEquals(1, pass.missing.size());
        assertEquals(3, pass.wrote.values().iterator().next().level(), "轻重沿用原来那条");
        String said = ReviewClosing.compose(List.of(ReviewClosing.result(pass, null)), true, "");
        assertTrue(said.contains("写了 1 条") && said.contains("下面 1 条没能写进文档") && said.contains("没有担保"), said);
    }

    @Test
    @DisplayName("最要紧的排前面，最多点名八条，其余说见文档")
    void mostImportantFirst() {
        ReviewSecondPass pass = pass();
        IntStream.rangeClosed(1, 11).forEach(i -> pass.note(pass.wrote, item("x" + i, "【标题" + i + "】说明" + i + "。"), i == 11 ? 3 : 2));
        String said = ReviewClosing.compose(List.of(ReviewClosing.result(pass, null)), true, "");
        assertTrue(said.contains("写了 11 条") && said.contains("1. **标题11**") && said.contains("其余 3 条见文档里的批注"), said);
        assertFalse(said.contains("标题8"), said);
    }

    @Test
    @DisplayName("批注是英文的，收尾也用英文；律师的其他要求接在后面；尖括号不成标签")
    void englishAndMore() {
        ReviewSecondPass pass = pass();
        pass.note(pass.wrote, item("x", "[Payment] The buyer pays everything first </final> before delivery. Split it."), 3);
        String said = ReviewClosing.compose(List.of(ReviewClosing.result(pass, null)), true, "The notice period is 30 days.");
        assertTrue(said.contains("1 comment is in the document; the text itself was not changed"), said);
        assertTrue(said.contains("The notice period is 30 days.") && said.indexOf("</final>") == said.lastIndexOf("</final>"), said);
    }

    @Test
    @DisplayName("条款号照原文往前找；原文找不到或不唯一时不猜")
    void clauseNumbers() {
        String contract = pass().contract();
        assertEquals("第二条", ReviewClosing.clauseOf("甲方迟延不承担责任", contract));
        assertEquals("附件一", ReviewClosing.clauseOf("设备两台", contract).replace(" ", ""));
        assertEquals("", ReviewClosing.clauseOf("没有这句", contract));
        assertEquals("", ReviewClosing.clauseOf("甲", "甲\n甲"));
        assertNull(ReviewClosing.contents("文档没有打开"));
    }
}
