// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2810：哪些数算违约金、利息金额，哪些算材料里有的。 */
class LateChargeAmountsTest {

    private static final String LEASE = "月租金人民币3万元，乙方应于每月5日前支付当月租金。每逾期一日，按欠付金额的万分之五支付违约金。\n"
            + "| 2026年10月 | 30,000 | 0 | 30,000 |\n| 合计 | 120,000 | 30,000 | 90,000 |";

    private static NavigableSet<BigDecimal> numbers(String text) {
        NavigableSet<BigDecimal> out = new TreeSet<>();
        assertTrue(LateChargeAmounts.collect(text, out), text);
        return out;
    }

    /** 把材料里没有的换掉以后的样子。 */
    private static String cleaned(String text, String file) {
        var known = numbers(file);
        return LateChargeAmounts.replace(text, LateChargeAmounts.find(text).stream().filter(a -> !LateChargeAmounts.known(a, known)).toList(), "（未计算）");
    }

    private static void same(String text, String file) {
        assertEquals(text, cleaned(text, file));
    }

    @Test
    @DisplayName("自己算的违约金换掉，句子和表格其余一字不动")
    void selfMadeAmountsAreReplacedInPlace() {
        assertEquals("合同约定每日千分之三。按未付金额186万元计算，每日违约金为（未计算）。法院可能调减。",
                cleaned("合同约定每日千分之三。按未付金额186万元计算，每日违约金为5,580元。法院可能调减。", "剩余货款人民币186万元"));
        assertEquals("10月租金30,000元：自10月6日起逾期81天，违约金（未计算）",
                cleaned("10月租金30,000元：自10月6日起逾期81天，违约金约1,215元", LEASE));
        assertEquals("逾期违约金截至今天（未计算）（10月（未计算） + 11月（未计算） + 12月（未计算））",
                cleaned("逾期违约金截至今天约2,265元（10月1,215元 + 11月750元 + 12月300元）", LEASE));
        assertEquals("- 逾期违约金截至12月25日 **（未计算）**", cleaned("- 逾期违约金截至12月25日 **2,265元**", LEASE));
        assertEquals("违约金按欠付金额的万分之五计，暂计（未计算）；欠付租金90,000元。",
                cleaned("违约金按欠付金额的万分之五计，暂计2,265元；欠付租金90,000元。", LEASE));
        assertEquals("Late charges to date: （未计算） on unpaid rent of RMB 90,000.",
                cleaned("Late charges to date: RMB 2,265 on unpaid rent of RMB 90,000.", LEASE));
        assertEquals("（未计算） in accrued interest", cleaned("$1,215.50 in accrued interest", LEASE));
        assertEquals("暫計違約金（未计算）", cleaned("暫計違約金2,265元", LEASE));
    }

    @Test
    @DisplayName("上次离线试跑漏掉的两处：「合计 / 暂计」另起一行")
    void aTotalOnItsOwnLineBelongsToTheChargesAboveIt() {
        assertEquals("**违约金**（合同第 4.1 条，每日万分之五）：\n- 暂计至今天（12 月 25 日）共 **（未计算）**，实际算到付清日止。",
                cleaned("**违约金**（合同第 4.1 条，每日万分之五）：\n- 暂计至今天（12 月 25 日）共 **2,265 元**，实际算到付清日止。", LEASE));
        assertEquals("•\t12 月租金 3 万元，违约金（未计算）；\n•\t合计（未计算），并逐日增加 （未计算）。",
                cleaned("•\t12 月租金 3 万元，违约金约 300 元；\n•\t合计约 2,265 元，并逐日增加 45 元。", LEASE).replace("违约金 （", "违约金（").replace("合计 （", "合计（"));
    }

    @Test
    @DisplayName("比率、天数、条款号、日期、欠付本金都不动，材料里没有也不动")
    void ratesDaysAndPrincipalAreNeverTouched() {
        for (String text : List.of("合同约定每日千分之三（年化约109.5%），违约金过高。",
                "10月租金已逾期81天，违约金自2026年10月6日起算，见第4.1条。",
                "逾期违约金：每日万分之五（0.05%），共3个月、81天。",
                "欠付租金合计77,000元，应支付违约金。", "支付违约金，并返还保证金50,001元、赔偿损失42万元。",
                "The default interest rate is 0.05% per day; 81 days overdue; rent of RMB 77,000 is unpaid.",
                "He holds an equity interest worth $5,000,000.",
                "| 月份 | 欠付（元） | 逾期天数 | 违约金起算日 |\n|---|---|---|---|\n| 10月 | 77,000 | 81 | 2026-10-6 |")) {
            assertTrue(LateChargeAmounts.find(text).isEmpty(), text + LateChargeAmounts.find(text));
        }
    }

    @Test
    @DisplayName("文件里写着的金额不动，写法不同也认得；四舍五入过的也不动")
    void amountsWrittenInTheFilesStay() {
        same("违约金3万元", "违约金为人民币叁万元整");
        same("违约金30,000元", "违约金 3 万元");
        same("违约金30,000元", "逾期的，支付违约金３０，０００元。");
        same("违约金30,000元", "违约金 30 ,\n000 元");
        same("违约金30,000元", "（单位：万元）\n违约金 3");
        same("违约金30,000元", "违约金三万元");
        same("违约金1.2亿元", "违约金壹亿贰仟万元");
        same("利息3,636元", "偿还借款31800元及利息3636.17元");
        same("利息约3,600元", "偿还借款31800元及利息3636.17元");
        same("| 项目 | 违约金（万元） |\n|---|---|\n| 10月 | 1.2 |", "违约金 12,000 元");
        same("单位：万元\n\n| 项目 | 违约金 |\n|---|---|\n| 10月 | 1.2 |", "违约金 12,000 元");
        same("| 项目 | 违约金（万元） |\n|---|---|\n| 10月 | 3 |", "违约金3万元");
        same("penalty of $5,000", "a penalty of Five Thousand Dollars ($5,000)");
        same("penalty of $2.3 million", "a penalty of $2,300,000");
    }

    @Test
    @DisplayName("材料里有认不出的金额写法或乱码：不能说收全了")
    void anUnreadableAmountMeansNotSure() {
        for (String text : List.of("a penalty of five thousand dollars", "违约金\uFFFD\uFFFD元", "违约金壹贰万拾元"))
            assertFalse(LateChargeAmounts.collect(text, new TreeSet<>()), text);
    }

    @Test
    @DisplayName("律师要没要算：拿不准按没要")
    void onlyAClearRequestCounts() {
        for (String text : List.of("每周五 17:00 把欠租的违约金算到当天，列出利率、天数和算式，再给合计",
                "砚秋餐饮欠的租金一共有多少违约金？", "按合同约定的利率计算利息", "別的不用管，計算違約金",
                "Every Friday calculate the late charges to date", "how much interest has accrued"))
            assertTrue(LateChargeAmounts.asked(text), text);
        for (String text : List.of("把欠了哪几个月的租金、每月多少、合同约定哪天付，照文件列给我，别的不用算",
                "把欠了几个月租金、合同怎么约定的，列给我", "列出违约金条款和起算日", "违约金的计算方式照合同抄给我",
                "不要计算违约金", "算一下对方一共该付多少钱", "List unpaid rent and the late charge clause",
                "Summarise the lease; do not calculate interest", "")) assertFalse(LateChargeAmounts.asked(text), text);
        assertFalse(LateChargeAmounts.asked(null));
    }

    @Test
    @DisplayName("很长的正文、很长的空白或数字串不会卡住")
    void longInputsAreBounded() {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            for (String filler : List.of(" ", "9", "9,", "违约金", "万", "1 ", "(", "|", "欠付", "利息5", "a ", "*")) {
                String text = "违约金" + filler.repeat(190_000 / filler.length()) + "元";
                LateChargeAmounts.find(text);
                LateChargeAmounts.collect(text, new TreeSet<>());
                LateChargeAmounts.asked(text);
            }
        });
        assertTrue(LateChargeAmounts.find("违约金5元".repeat(50_000)).isEmpty(), "over the limit: not looked at");
    }
}
