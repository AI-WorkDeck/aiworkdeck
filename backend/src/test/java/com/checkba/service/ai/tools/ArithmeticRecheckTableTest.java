// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 收尾算式复核的误报表（dev-board#2625）。
 *
 * <p>病灶：{@code 1,200,000 × 0.08% × 20 = 1,200,000 × 0.0008 × 20 = 19,200} 被拆成两段：
 * 「1,200,000 × 0.08% × 20 = 1,200,000」与「0.0008 × 20 = 19,200」，两处都判错，模型照提醒把正确的金额「更正」掉。
 * 规矩：写出的结果是对的，就一定不报；拿不准（算式边界不完整、结果后面还接着算）就不报。
 */
class ArithmeticRecheckTableTest {

    /** 结果正确或无法确定：一律不报。 */
    static Stream<String> silent() {
        return Stream.of(
                // 连等式（实录 xp3 / xp2 / batch）
                "违约金 = 1,200,000 × 0.08% × 20 = 1,200,000 × 0.0008 × 20 = 19,200 元",
                "违约金 = 1,200,000 元 × 0.05% × 20 天 = 1,200,000 × 0.0005 × 20 = 12,000 元。",
                "违约金 = 1,200,000 × 0.1% × 20 = 1,200,000 × 0.001 × 20 = 24,000 元",
                "更正：违约金 = 1,200,000 × 0.08% × 20 = 1,200,000 × 0.0008 × 20 = 1,200,000 × 0.016 = 19,200 元。",
                "违约金 = 1,200,000 × 0.05% × 20 = 1,200,000 × 0.01 = 12,000 元。",
                "**违约金** = **1,200,000 × 0.08% × 20** = **1,200,000 × 0.0008 × 20** = **19,200 元**",
                "1200000×0.08%×20=1200000×0.0008×20=19200元",
                "1,200,000 * 0.08% * 20 = 1,200,000 * 0.0008 * 20 = 19,200",
                "1,200,000 x 0.08% x 20 = 1,200,000 x 0.0008 x 20 = 19,200",
                // 连等式中间一步写错、但最初的算式与最后结果一致：最终金额是对的，不报
                "违约金 = 1,200,000 元 × 0.05% × 20 天 = 1,200,000 × 0.001 × 20 = 12,000 元",
                // 中间换了一种分步写法
                "1,200,000 × 0.1% = 1,200 × 20 = 24,000 元",
                "1,200,000 × 0.1% × 20 = 1,200 元 × 20 = 24,000 元",
                // 按日违约金
                "每日违约金 1,200,000 × 0.1% = 1,200 元，逾期 20 天合计 1,200 × 20 = 24,000 元。",
                "每日违约金 = 1,200,000 × 0.05% = 600 元/日 × 20 日 = 12,000 元",
                "1,200 元/日 × 20 日 = 24,000 元",
                // 结果后面还接运算：算式没写完，拿不准
                "1,200,000 × 0.1% = 1,200 × 20 天",
                // 括号把左边截断：只看到半个算式
                "(1,200,000 + 300,000) × 0.05% × 20 = 15,000 元",
                "（1,200,000 + 300,000）× 0.05% = 750 元",
                "1,200,000 ×（0.05% × 20）= 12,000 元",
                // 万 / 亿
                "38亿 × 0.0348% = 132.24万元",
                "本金 500万 × 年利率 3.85% = 19.25万元",
                "注册资本 2亿 × 15% = 3,000万元",
                "1.2亿 × 0.05% × 30 = 180万 元",
                // 千分位、小数
                "1,234,567.89 + 10.11 = 1,234,578 元",
                "2,500 ÷ 3 ≈ 833.33",
                "100 ÷ 3 = 33.3",
                // 百分数换算与比例
                "1,200 ÷ 1,200,000 = 0.1%",
                "40% + 20% + 10% = 70%",
                "0.05% = 0.0005",
                // 区间、日期、条款号、没有算式
                "违约金比例在 0.05%-0.1% 之间，即 600-1,200 元/日。",
                "签署日期 2026/12/22，第 5.2 条 = 第 6 条",
                "合同总价 1,200,000 元，违约金 12,000 元。",
                "按合同 1,200,000 × 0.05% = 600 元",
                // 复审 r1 B2：认不全整条数值 / 算式边界时一律不报
                "金额：１２０００００ × 0.08% × 20 = 19,200 元。",
                "1，200，000 × 0.08% × 20 = 19,200 元。",
                "１,200 × 20 = 24,000 元",
                "1 200 000 × 0.1% × 20 = 24,000 元",
                "1'200'000 × 0.1% × 20 = 24,000",
                "1,200,000 × 0.08% × 20 = 19.2千元",
                "1,200,000 × 0.5% × 20 = 0.12 百万元",
                "1,200,000 × 0.1% × 20 = 24 thousand",
                "1,200,000 × 0.1% × 20 = 24k",
                "1200港币 × 0.1% × 20 = 24港币",
                "1200 \\times 0.1% × 20 = 24",
                "1200 \\cdot 0.1% × 20 = 24",
                "1200 · 0.1% × 20 = 24",
                "[(1200 + 300)] × 0.1% × 20 = 30",
                "(1200 + 300) ×         0.1% × 20 = 30",
                "日期 2026/12/22 = 2026年12月22日",
                "1,200,000 ×\n0.1% × 20 = 24,000 元",
                "1,200,000 × 0.1%\n× 20 = 24,000 元",
                "违约金 = 1,200,000 × 0.1% × 20\n= 24,000 元",
                "1,200,000 × 0.1% × 20 ＝ 24，000 元",
                "1,200,000 × 0.1% × 20 = 24 000 元",
                "600-1,200 × 20 = 12,000-24,000 元",
                "日违约金：1,200,000 × 0.05% = 600 元/天",
                "24,000 元 ÷ 20 = 1,200 元/日",
                "12000 = 1200000 × 0.05% × 20",
                "| 1,200,000 × 0.1% × 20 = 24,000 | 元 |",
                "利息 = 100万 × 3.85% × 90 / 365 = 9,493.15 元",
                "120 万元 × 0.1% × 20 = 2.4 万元",
                "(1) 1,200 × 20 = 2,400 元"
        );
    }

    @ParameterizedTest
    @MethodSource("silent")
    void correctOrUncertainResultsAreNeverFlagged(String text) {
        List<Arithmetic.Mismatch> found = Arithmetic.findMismatches(text);
        assertTrue(found.isEmpty(), text + " -> " + found);
    }

    /** 确实算错：仍然要报，并给出正确值。 */
    static Stream<Arguments> wrong() {
        return Stream.of(
                Arguments.of("违约金 = 1,200,000 × 0.1% × 20 = 240,000 元", "24000"),
                Arguments.of("违约金 = 1,200,000 × 0.05% × 20 = 1,200,000 × 0.0005 × 20 = 1,200 元", "12000"),
                Arguments.of("1,200,000 × 0.08% × 20 = 1,920 元", "19200"),
                Arguments.of("每日违约金 1,200,000 × 0.1% = 12,000 元", "1200"),
                Arguments.of("2.7137% × 0.983% = 0.00267%", "0.0266757%"),
                Arguments.of("38亿 × 0.01082% = 411.2万元", "41.116万"),
                Arguments.of("合计 40% + 20% + 10% = 60%", "70%"),
                Arguments.of("100万 ÷ 4 = 2.5万", "25万"),
                Arguments.of("500万 × 3.85% = 1.925万元", "19.25万"),
                Arguments.of("1200000*0.001*20=2400", "24000"),
                Arguments.of("1,200,000 x 0.05% x 20 = 24,000 元", "12000"),
                // 连等式整条都错：报一次，按最初的算式给出正确值
                Arguments.of("1,200,000 × 0.1% × 20 = 1,200,000 × 0.001 × 20 = 2,400 元", "24000"),
                // 列表符号开头、带「约」
                Arguments.of("- 违约金：1,200,000 × 0.1% × 20 = 240,000 元", "24000"),
                Arguments.of("* 1,200,000 × 0.1% × 20 = 240,000 元", "24000"),
                Arguments.of("1. 1,200 × 20 = 2,400 元", "24000"),
                Arguments.of("38亿 × 0.0348% ≈ 13.2万", "132.24万"),
                Arguments.of("1,200 ÷ 1,200,000 = 1%", "0.1%"),
                // 复审 r1 B1：下一行的编号或数字不能把上一行的真错误盖掉
                Arguments.of("1,200,000 × 0.1% × 20 = 240,000 元\n2. 下一项", "24000"),
                Arguments.of("1,200,000 × 0.1% × 20 = 240,000 元\n\n20 天逾期", "24000"),
                Arguments.of("1,200,000 × 0.1% × 20 = 240,000 元\n- 下一项", "24000"),
                Arguments.of("单价：1,200 × 20 = 2,400 元。", "24000"),
                Arguments.of("Penalty: 1,200,000 × 0.1% × 20 = 240,000", "24000"),
                Arguments.of("（1,200 × 20 = 2,400 元）", "24000"),
                Arguments.of("2. 1,200 × 20 = 2,400 元", "24000")
        );
    }

    /** 复审 r1 B1 原样：两行各有一处 #1922 的十倍错，两处都要报。 */
    @org.junit.jupiter.api.Test
    void anErrorOnTheNextLineDoesNotHideThisOne() {
        List<Arithmetic.Mismatch> found = Arithmetic.findMismatches("38亿 × 0.01082% = 411.2万元\n2.7137% × 0.983% = 0.00267%");
        assertEquals(2, found.size(), found.toString());
        assertEquals("41.116万", found.get(0).recomputed());
        assertEquals("0.0266757%", found.get(1).recomputed());
    }

    @ParameterizedTest
    @MethodSource("wrong")
    void genuinelyWrongArithmeticIsStillFlagged(String text, String recomputed) {
        List<Arithmetic.Mismatch> found = Arithmetic.findMismatches(text);
        assertEquals(1, found.size(), text + " -> " + found);
        assertEquals(recomputed, found.get(0).recomputed(), text);
    }

    /** 复审 r1 P1：长答复与病态输入都要在有限时间内返回，出错就静默，不抛到编排器。 */
    @org.junit.jupiter.api.Test
    void longAnswersAndPathologicalInputStayBoundedAndNeverThrow() {
        String paragraph = "根据当前合同第五条约定，违约金 = 1,200,000 × 0.08% × 20 = 1,200,000 × 0.0008 × 20 = 19,200 元。"
                + "每日违约金 1,200,000 × 0.08% = 960 元，逾期 20 天合计 960 × 20 = 19,200 元。另附说明若干文字。\n";
        StringBuilder answer = new StringBuilder();
        while (answer.length() < 200_000) answer.append(paragraph);
        answer.append("最后：1,200,000 × 0.1% × 20 = 240,000 元\n");
        String[] inputs = {
                answer.toString(),
                "1" + " × 1".repeat(990) + " = 2",                                  // 接近单行上限的长连乘
                ("1 × 1".repeat(1000) + " = 2\n").repeat(50),                       // 很多行超长段（超过单行上限，跳过）
                "1" + " ".repeat(3_990) + "× 2 = 3",                                  // 长空白
                "9".repeat(3_000) + " × 9 = 1",                                      // 超长数字
                ("1," + "000,".repeat(900) + "000 × 2 = 1\n").repeat(40),
                "(".repeat(200_000),
                "1 × 2 = 3\n".repeat(20_000),
        };
        for (String in : inputs) {
            long t0 = System.nanoTime();
            List<Arithmetic.Mismatch> found = Arithmetic.findMismatches(in);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 3_000, "took " + ms + " ms for input of " + in.length() + " chars");
            assertTrue(found.size() <= 20, "capped: " + found.size());
        }
        List<Arithmetic.Mismatch> found = Arithmetic.findMismatches(answer.toString());
        assertTrue(found.stream().allMatch(m -> m.recomputed().equals("24000")), found.toString());
    }
}
