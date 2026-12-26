// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 合同里的数由程序算，模型只抄（dev-board#2826）。 */
class ReviewFiguresTest {

    private static ReviewFigures of(String answer, String contract) {
        return ReviewFigures.of("```json\n" + answer.replace('\'', '"') + "\n```", contract);
    }

    @Test
    @DisplayName("合计对不上：算出相差多少，告诉模型，点到它的批注算确有问题")
    void totalsThatDoNotAddUp() {
        String contract = "设备 1,200,000元，安装 300,000元，培训 80,000元，合计 1,780,000元。";
        var f = of("{'totals':[{'at':'附件一','what':'价款','items':['1,200,000','300,000','80,000'],'total':'1,780,000'}]}", contract);
        assertTrue(f.forReview().contains("1,580,000.00") && f.forReview().contains("200,000.00"), f.forReview());
        assertTrue(f.about("合计写 178 万元，不对").get(0).problem(), "写成万元也认得");
        assertTrue(f.about("合计1,780,000元应为1,580,000元").get(0).problem());
        assertTrue(f.about("第3条违约金过低").isEmpty());
    }

    @Test
    @DisplayName("合计对得上：不打扰写批注的模型，核对时说明加法没有错")
    void totalsThatAddUp() {
        var f = of("{'totals':[{'at':'附件一','what':'价款','items':['1,200,000','300,000'],'total':'1,500,000'}]}", "1,200,000元，300,000元，合计1,500,000元");
        assertEquals("", f.forReview());
        assertFalse(f.about("合计1,500,000元算错了").get(0).problem());
        var inTenThousands = of("{'totals':[{'at':'附件一','what':'价款','items':['120','30'],'total':'1,500,000元'}]}", "单位：万元 120 30 合计1,500,000元");
        assertEquals("", inTenThousands.forReview(), "表头写着万元");
    }

    @Test
    @DisplayName("抄来的数合同里没有：整项不用")
    void figuresNotInTheContractAreIgnored() {
        assertTrue(of("{'totals':[{'at':'附件一','what':'价款','items':['1,200,000','310,000'],'total':'1,500,000'}]}", "1,200,000元，300,000元，合计1,500,000元").facts.isEmpty());
        assertTrue(of("{'amounts':[{'what':'保证金','values':[{'at':'第5条','value':'555,000元','quote':'保证金555,000元'},{'at':'附件三','value':'450,000元','quote':'没有这句'}]}]}",
                "保证金555,000元。附件三 450,000元").facts.isEmpty());
        assertTrue(ReviewFigures.of("答不出来", "合同").facts.isEmpty());
    }

    @Test
    @DisplayName("同一笔钱两处不同：提示核对，不当成合同一定有错；单位不同的不比")
    void oneSumInTwoPlaces() {
        String contract = "第5条 保证金555,000元。附件三 保证金450,000元。";
        var f = of("{'amounts':[{'what':'保证金','values':[{'at':'第5条','value':'555,000元','quote':'保证金555,000元'},{'at':'附件三','value':'450,000元','quote':'保证金450,000元'}]}]}", contract);
        assertTrue(f.forReview().contains("555,000") && f.forReview().contains("450,000"));
        assertFalse(f.facts.get(0).problem());
        assertTrue(of("{'amounts':[{'what':'宽限','values':[{'at':'一','value':'30日','quote':'宽限30日'},{'at':'二','value':'2个月','quote':'宽限2个月'}]}]}", "宽限30日；宽限2个月").facts.isEmpty());
    }

    @Test
    @DisplayName("有一段时间没有付款安排：算出从哪天到哪天；抄不全的不算")
    void timeNobodyPaysFor() {
        String free = "'free':[['2027-01-01','2027-05-31']],";
        var f = of("{'periods':[{'what':'租金','from':'2027-01-01','to':'2028-12-31'," + free + "'paid':[{'from':'2027-07-01','to':'2027-12-31'},{'from':'2028-01-01','to':'2028-12-31'}]}]}", "x");
        assertTrue(f.forReview().contains("2027-06-01") && f.forReview().contains("2027-06-30"), f.forReview());
        assertTrue(f.about("2027年6月的租金没有写").get(0).problem());
        assertTrue(of("{'periods':[{'what':'租金','from':'2027-01-01','to':'2028-12-31','free':[],'paid':[{'from':'2027-01-01','to':'2027-03-31'}]}]}", "x").facts.isEmpty(), "大半没有着落是没抄全");
        assertTrue(of("{'periods':[{'what':'租金','from':'2027-01-01','to':'2027-12-31','free':[],'paid':[{'from':'2027-01-01','to':'2027-06-30'},{'from':'','to':''}]}]}", "x").facts.isEmpty());
    }

    @Test
    @DisplayName("谁欠谁：只在核对时说明收钱的是哪一方")
    void whoOwesWhom() {
        var f = of("{'debts':[{'at':'附件二','debtor':'丙方','creditor':'甲方','amount':'172.00'}]}", "丙方应付甲方172.00万元");
        assertEquals("", f.forReview());
        assertTrue(f.about("172万元往来款").get(0).text().contains("甲方 是收钱的一方"));
    }
}
