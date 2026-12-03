// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 计算器与收尾算式复核（dev-board#1922）。 */
class ArithmeticTest {

    private static BigDecimal eval(String e) {
        return Arithmetic.evaluate(e);
    }

    @Test
    void evaluatesWithUnitsAndPrecedence() {
        assertEquals(0, new BigDecimal("0.00026675671").compareTo(eval("2.7137% × 0.983%")));
        assertEquals(0, new BigDecimal("411160").compareTo(eval("38亿 × 0.01082%")));
        assertEquals(0, new BigDecimal("14").compareTo(eval("2 + 3 * 4")));
        assertEquals(0, new BigDecimal("20").compareTo(eval("(2 + 3) × 4")));
        assertEquals(0, new BigDecimal("1322400").compareTo(eval("38亿元 x 0.0348%")));
        assertEquals(0, new BigDecimal("2500").compareTo(eval("1万 ÷ 4")));
        assertEquals(0, new BigDecimal("-1").compareTo(eval("-3 + 2")));
        assertEquals(0, new BigDecimal("1234567").compareTo(eval("1,234,567")));
        assertThrows(IllegalArgumentException.class, () -> eval("1 / 0"));
        assertThrows(IllegalArgumentException.class, () -> eval("abc"));
        assertThrows(IllegalArgumentException.class, () -> eval("(1 + 2"));
    }

    /** 实录两处 10 倍错：都要抓到，且给出正确值。 */
    @Test
    void catchesTheTenfoldErrorsFromTheIncident() {
        List<Arithmetic.Mismatch> wrong = Arithmetic.findMismatches(
                "第一条路径：2.7137% × 0.983% = 0.00267%。按 38亿估值：38亿 × 0.01082% = 411.2万元。");
        assertEquals(2, wrong.size(), wrong.toString());
        assertEquals("0.00267%", wrong.get(0).written());
        assertEquals("0.0266757%", wrong.get(0).recomputed());
        assertEquals("411.2万元", wrong.get(1).written());
        assertEquals("41.116万", wrong.get(1).recomputed());
    }

    /** 2026-12-03 评测实录（qwen3.7-flash）：结果写成 Markdown 粗体，没调计算器，又错了 10 倍。 */
    @Test
    void catchesErrorsInsideMarkdownEmphasis() {
        List<Arithmetic.Mismatch> wrong = Arithmetic.findMismatches(
                "**间接持股比例**：2.7137% × 0.983% = **0.026675671%**\n"
                        + "38 亿 × 0.026675671% ≈ **101,367.55 元**（约 10.14 万元）");
        assertEquals(1, wrong.size(), wrong.toString());
        assertEquals("101,367.55 元", wrong.get(0).written());
        assertEquals("1013680", wrong.get(0).recomputed());
        assertTrue(Arithmetic.findMismatches("`38亿 × 0.0348%` = `1,322,400 元`").isEmpty());
    }

    @Test
    void acceptsCorrectAndRoundedResults() {
        assertTrue(Arithmetic.findMismatches("2.7137% × 0.983% = 0.02668%").isEmpty());
        assertTrue(Arithmetic.findMismatches("2.7137%×0.983%=0.0267%").isEmpty());
        assertTrue(Arithmetic.findMismatches("0.026676% + 0.008124% = 0.0348%").isEmpty());
        assertTrue(Arithmetic.findMismatches("38亿 × 0.0348% ≈ 132.24万元").isEmpty());
        assertTrue(Arithmetic.findMismatches("38亿 × 0.0348% 约等于 132万").isEmpty());
        assertTrue(Arithmetic.findMismatches("3800000000 × 0.000348 = 1,322,400 元").isEmpty());
        assertTrue(Arithmetic.findMismatches("违约金 = 100万 × 20% = 20万").isEmpty());
        assertTrue(Arithmetic.findMismatches("1.5% 乘以 54.16% 乘以 1% 等于 0.008124%").isEmpty());
    }

    @Test
    void ignoresTextWithoutAClaim() {
        assertTrue(Arithmetic.findMismatches("签署日期 2026-12-02，持股 2.7137%。").isEmpty());
        assertTrue(Arithmetic.findMismatches("第 3 条 = 第 4 条").isEmpty());
        assertTrue(Arithmetic.findMismatches("").isEmpty());
        assertTrue(Arithmetic.findMismatches(null).isEmpty());
    }

    @Test
    void catchesWrongSumsAndDivisions() {
        assertEquals(1, Arithmetic.findMismatches("0.02668% + 0.00812% = 0.348%").size());
        assertEquals(1, Arithmetic.findMismatches("100万 ÷ 4 = 2.5万").size());
    }

    @Test
    void calculatorToolFormatsPercentAndAmount() {
        CalculatorTools tools = new CalculatorTools();
        assertTrue(tools.calculate("2.7137% × 0.983%").contains("0.026676%"));
        assertTrue(tools.calculate("38亿 × 0.0348%").contains("1322400"));
        assertTrue(tools.calculate("38亿 × 0.0348%").contains("132.24万"));
        assertTrue(tools.calculate("1 / 0").startsWith("错误："));
    }
}
