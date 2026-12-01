// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.insight;

import com.checkba.service.insight.CaseFileCrossCheck.Conflict;
import com.checkba.service.insight.CaseFileCrossCheck.Fact;
import com.checkba.service.insight.CaseFileCrossCheck.Kind;
import com.checkba.service.insight.CaseFileCrossCheck.Source;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 对照卷宗核对的确定性抽取与比对（dev-board#1891）。 */
class CaseFileCrossCheckTest {

    /** 宣传片 E 场景的银行流水照片识别结果：表头一行、两笔交易。 */
    static final String STATEMENT = """
            中国工商银行 个人账户交易明细
            交易日期 摘要 金额 对方户名
            2026-03-15 转账 50,000.00 张三
            2026-03-20 消费 128.00 某超市
            """;

    private static List<Conflict> check(String complaint, String... evidence) {
        List<Source> sources = new java.util.ArrayList<>();
        for (int i = 0; i < evidence.length; i++) {
            sources.add(new Source((long) (100 + i), "证据" + (i + 1) + ".jpg", CaseFileCrossCheck.evidenceSegments(evidence[i])));
        }
        return CaseFileCrossCheck.compare(CaseFileCrossCheck.documentSegments(complaint), sources);
    }

    @Test
    @DisplayName("起诉状写3月5日、流水照片是3月15日：恰好报这一处，两边原文、文件与位置齐全，建议按原写法改成3月15日")
    void complaintDateVersusStatement() {
        String complaint = "原告诉称：\n原告于3月5日通过银行转账向被告张三支付借款人民币50,000元。被告至今未还。";
        List<Conflict> conflicts = check(complaint, STATEMENT);

        assertEquals(1, conflicts.size(), conflicts.toString());
        Conflict c = conflicts.get(0);
        assertEquals(Kind.DATE, c.kind());
        assertEquals("3月5日", c.docRaw());
        assertEquals("2026-03-15", c.evidenceRaw());
        assertEquals("证据1.jpg", c.evidenceFile());
        assertEquals(100L, c.evidenceFileId());
        assertEquals("第3行", c.evidenceLocator());
        assertEquals("第2段", c.docLocator());
        assertTrue(complaint.contains(c.docQuote()) && c.docQuote().contains(c.docRaw()), "文书引文必须是原文逐字片段");
        assertTrue(STATEMENT.contains(c.evidenceQuote()) && c.evidenceQuote().contains(c.evidenceRaw()));
        assertEquals(List.of("人民币50,000元"), c.anchors());
        assertEquals("3月15日", c.suggestedText());
    }

    @Test
    @DisplayName("带年份的写法按原写法给建议：2026年3月5日 → 2026年3月15日")
    void fullDateSuggestionKeepsStyle() {
        List<Conflict> conflicts = check("2026年3月5日，原告通过银行转账向被告张三支付借款人民币50,000元。", STATEMENT);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertEquals("2026年3月5日", conflicts.get(0).docRaw());
        assertEquals("2026年3月15日", conflicts.get(0).suggestedText());
    }

    @Test
    @DisplayName("两边一致（3月15日）不报")
    void equalDatesProduceNothing() {
        assertTrue(check("原告于2026年3月15日通过银行转账向被告张三支付借款人民币50,000元。", STATEMENT).isEmpty());
        assertTrue(check("原告于3月15日通过银行转账向被告支付借款50,000元。", STATEMENT).isEmpty());
    }

    @Test
    @DisplayName("大写金额解析，并能当锚点认出同一笔")
    void capitalAmounts() {
        assertEquals(0, new BigDecimal("50000").compareTo(CaseFileCrossCheck.parseCapital("伍万", null, null)));
        assertEquals(0, new BigDecimal("123456.78").compareTo(CaseFileCrossCheck.parseCapital("壹拾贰万叁仟肆佰伍拾陆", "柒", "捌")));
        assertEquals(1005L, CaseFileCrossCheck.parseChineseInteger("壹仟零伍"));
        assertEquals(100_000L, CaseFileCrossCheck.parseChineseInteger("拾万"));
        assertEquals(120_000_000L, CaseFileCrossCheck.parseChineseInteger("壹亿贰仟万"));
        assertNull(CaseFileCrossCheck.parseChineseInteger("二〇二六"), "无单位连写不是金额");
        assertNull(CaseFileCrossCheck.parseChineseInteger("万"));

        List<Fact> facts = CaseFileCrossCheck.extract("借款本金人民币伍万元整（¥50,000.00）");
        List<Fact> amounts = facts.stream().filter(f -> f.kind() == Kind.AMOUNT).toList();
        assertEquals(2, amounts.size(), facts.toString());
        assertTrue(amounts.stream().allMatch(f -> f.value().equals("50000")), amounts.toString());

        List<Conflict> conflicts = check("原告于2026年3月5日向被告张三转账支付借款人民币伍万元整。", STATEMENT);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertEquals(Kind.DATE, conflicts.get(0).kind());
        assertEquals(List.of("伍万元整"), conflicts.get(0).anchors());
    }

    @Test
    @DisplayName("金额对不上：同一天同一事件，按原写法给建议；大写金额不给建议")
    void amountConflict() {
        String statement = "交易日期 摘要 金额\n2026-03-15 转账 55,000.00\n";
        List<Conflict> conflicts = check("2026年3月15日，原告向被告转账支付借款人民币50,000元。", statement);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertEquals(Kind.AMOUNT, conflicts.get(0).kind());
        assertEquals("人民币50,000元", conflicts.get(0).docRaw());
        assertEquals("人民币55,000元", conflicts.get(0).suggestedText());

        conflicts = check("2026年3月15日，原告向被告转账支付借款人民币伍万元整。", statement);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertNull(conflicts.get(0).suggestedText(), "大写金额交给律师自己写");
    }

    @Test
    @DisplayName("说的不是同一类事（签订 vs 转账）即使金额相同也不报")
    void differentEventNotCompared() {
        assertTrue(check("2026年3月5日，原告与被告签订《借款合同》，约定借款50,000元。", STATEMENT).isEmpty());
    }

    @Test
    @DisplayName("同一句里同类值对不上的不止一个（不知道谁对谁）不报")
    void ambiguousIsSkipped() {
        assertTrue(check("原告于3月5日、3月6日分两次向被告张三转账支付50,000元。", STATEMENT).isEmpty());
    }

    @Test
    @DisplayName("文书的日期在另一笔关联交易里出现过，就算有据不报")
    void corroboratedElsewhere() {
        String statement = "交易日期 摘要 金额\n2026-03-05 转账 50,000.00\n2026-03-15 转账 50,000.00\n";
        assertTrue(check("原告于2026年3月5日向被告转账支付50,000元。", statement).isEmpty());
    }

    @Test
    @DisplayName("没有共同锚点（金额、主体、账号都对不上）不比")
    void noAnchorNoComparison() {
        assertTrue(check("原告于2026年3月5日向被告转账支付80,000元。", STATEMENT).isEmpty());
    }

    @Test
    @DisplayName("单据照片一项一行：靠整份短材料那一段关联；账号、信用代码、企业名照样抽")
    void receiptKeyValueLines() {
        String receipt = """
                业务回单（付款）
                交易日期：2026年03月15日
                付款人：张三
                收款人：北京某某科技有限公司
                收款账号：6222 0012 3456 7890 123
                金额：人民币50,000.00元
                """;
        List<Conflict> conflicts = check(
                "原告于2026年3月5日向被告北京某某科技有限公司（统一社会信用代码91110108MA0123456G）账号6222001234567890123转账支付50,000元。",
                receipt);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertEquals(Kind.DATE, conflicts.get(0).kind());
        assertEquals("全文", conflicts.get(0).evidenceLocator());
        assertEquals("2026年3月15日", conflicts.get(0).suggestedText());

        List<Fact> facts = CaseFileCrossCheck.extract(
                "被告北京某某科技有限公司（统一社会信用代码91110108MA0123456G）账号6222 0012 3456 7890 123");
        assertTrue(facts.stream().anyMatch(f -> f.kind() == Kind.PARTY && f.raw().equals("北京某某科技有限公司")), facts.toString());
        assertTrue(facts.stream().anyMatch(f -> f.kind() == Kind.USCC), facts.toString());
        assertTrue(facts.stream().anyMatch(f -> f.kind() == Kind.ACCOUNT && f.value().equals("6222001234567890123")), facts.toString());
    }

    @Test
    @DisplayName("扫描件分页标记：定位写到第几页第几行")
    void pageLocator() {
        String scan = "--- 第 2 页 ---\n交易日期 摘要 金额\n2026-03-15 转账 50,000.00\n";
        List<Conflict> conflicts = check("原告于2026年3月5日向被告转账支付50,000元。", scan);
        assertEquals(1, conflicts.size(), conflicts.toString());
        assertEquals("第2页 第2行", conflicts.get(0).evidenceLocator());
    }
}
