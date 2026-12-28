// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 噪音线（dev-board#2810）：10 份不同类型案件的结果，文件与结果对同一金额的写法混着来。至多 1 份点出其实写在文件里的金额。
 * 案件全是虚构的。
 */
class LateChargeSamplesTest {

    /** file：能读到的文件里写着的；result：结果；own：结果里 AI 自己算出来的违约金、利息金额（该点出来的），按先后。 */
    record Sample(String name, String file, String result, List<String> own) {}

    static final List<Sample> SAMPLES = List.of(
            new Sample("民间借贷", """
                    今借到人民币贰拾万元整（¥200,000.00），年利率12%，2026年9月1日前归还。逾期不还的，另付违约金3万5千元。
                    还款记录：2026年6月1日还利息陆仟元整。""", """
                    # 借款与还款情况
                    - 本金 200,000 元，年利率 12%。
                    - 已收利息 6,000 元（还款记录）。
                    - 借条约定逾期另付违约金 35,000 元。
                    - 截至今天逾期利息约 7,600 元。""", List.of("7,600 元")),
            new Sample("装修工程款", """
                    合同总价捌拾陆万元整。逾期付款的，按未付金额每日万分之三支付违约金；工期每延误一天扣2,000元。已付 516,000 元。""", """
                    ## 三、逾期付款与违约金
                    已付 516,000 元，尚欠 344,000 元。
                    | 事项 | 约定 | 金额 |
                    |---|---|---|
                    | 逾期付款违约金 | 每日万分之三 | 103.20元/日 |
                    | 工期延误 | 每天 | 2,000元 |
                    按尚欠 344,000 元计，每日违约金 103.2 元。""", List.of("103.20元")),
            new Sample("股权转让", """
                    转让价款为1亿2000万元。一方根本违约的，应向守约方支付违约金贰仟肆佰万元整。逾期付款的，按日万分之五计收违约金。""", """
                    一方根本违约的违约金为 2,400 万元，即转让价款 1.2 亿元的 20%。
                    按首期未付款计算，每日违约金为 3万元。""", List.of("3万元")),
            new Sample("设备融资租赁（表格，单位：万元）", """
                    单位：万元
                    期次\t租金\t逾期利息\t违约金
                    1\t38.50\t0.42\t1.20
                    2\t38.50\t0.18\t0.60""", """
                    | 期次 | 租金（元） | 逾期利息（元） | 违约金（元） |
                    |---|---|---|---|
                    | 1 | 385,000 | 4,200 | 12,000 |
                    | 2 | 385,000 | 1,800 | 6,000 |
                    | 合计 | 770,000 | 6,000 | 18,000 |""", List.of("18,000")),
            new Sample("金融借款判决", """
                    判令被告偿还借款本金叁佰万元及截至2026年3月21日的利息叁仟柒佰伍拾元伍角、罚息18 250.75元；案件受理费30,800元由被告负担。""", """
                    判决主文：偿还本金 300 万元，利息 3,750.50 元、罚息 18,250.75 元；案件受理费 30,800 元。
                    自判决次日起另计罚息，截至今天为 21,900 元。""", List.of("21,900 元")),
            new Sample("Loan agreement (English)", """
                    Schedule (RMB thousand)
                    Principal 12,500
                    Accrued interest 1,250
                    A late fee of RMB 30k is payable on each default. Liquidated damages: fifty thousand US dollars.""", """
                    ## Loan position
                    - Accrued interest is RMB 1,250,000 (Schedule).
                    - A late fee of RMB 30,000 applies to each default.
                    - Liquidated damages are US$50,000.
                    - Default interest to date comes to RMB 86,400.""", List.of("RMB 86,400")),
            new Sample("房屋买卖", """
                    房屋总价人民币3,680,000元，定金10万元。买方逾期超过30日的，卖方有权解除合同，买方按总价的20%支付违约金。""", """
                    买方已付定金 100,000 元。按总价 368 万元的 20% 计，解除合同的违约金为 736,000 元。
                    合同未约定逾期利息。""", List.of("736,000 元")),
            new Sample("劳动争议（没有违约金数字）", """
                    月工资15,000元，竞业限制违约金为离职前十二个月工资的3倍，补偿金每月4500元。""", """
                    竞业限制违约金约定为离职前十二个月工资的 3 倍，是否过高需要评估。月工资 1.5 万元，每月补偿金 4,500 元。
                    违约金年化折算没有意义；逾期天数 81 天只是工资拖欠的天数。""", List.of()),
            new Sample("建材采购（修订中的合同，全角数字）", """
                    第七条 乙方逾期交货的，应支付违约金人民币3⟦原:2⟧0,000元；逾期超过１５日的，违约金为５万元。""", """
                    第七条现行文字：逾期交货违约金 30,000 元；逾期超过 15 日的，违约金 50,000 元。未见已实际收取的违约金。""", List.of()),
            new Sample("商标许可（港币、欧元）", """
                    未按期支付许可费的，另付滞纳金港币伍万元整。提前终止的，违约金为三万欧元。许可费每年 HK$1,200,000。""", """
                    滞纳金 HK$50,000；提前终止的违约金 €30,000。
                    许可费每年 120 万港元。若按年息 5% 计，一年利息为 6 万港元。""", List.of("6 万港元")));

    @Test
    @DisplayName("10 份新样本：点出文件里写着的金额的至多 1 份；自己算的都点出来")
    void atMostOneOfTenResultsNamesAnAmountThatIsInTheFiles() {
        StringBuilder out = new StringBuilder();
        int noisy = 0, missed = 0, own = 0;
        for (Sample s : SAMPLES) {
            var numbers = new TreeSet<BigDecimal>();
            boolean clear = LateChargeAmounts.collect(s.file(), numbers);
            List<String> named = !clear ? List.of() : LateChargeAmounts.named(LateChargeAmounts.find(s.result()).stream().filter(a -> !LateChargeAmounts.known(a, numbers)));
            boolean wrong = !s.own().containsAll(named), lost = !named.containsAll(s.own());
            if (wrong) noisy++;
            if (!s.own().isEmpty()) own++;
            if (lost) missed++;
            out.append(s.name()).append("：点出 ").append(named).append("，应为 ").append(s.own()).append(wrong ? "  <<< 误点" : "").append(lost ? "  <<< 漏点" : "").append('\n');
        }
        out.append("误点 ").append(noisy).append(" / 10；漏点 ").append(missed).append(" / ").append(own);
        System.out.println(out);
        assertTrue(noisy <= 1, out.toString());
        assertTrue(missed <= 1, out.toString());
    }
}
