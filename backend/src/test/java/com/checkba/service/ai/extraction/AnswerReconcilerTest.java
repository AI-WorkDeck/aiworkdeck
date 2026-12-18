// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表格审阅录屏第一轮（film round 1）的服务端规则：被修改的「原条款」必须是另一段原文（#13）、
 * 结论是「未约定」就不给标题值（#20）、适用法律不认「根据《民法典》订立」的鉴于条款（#18）、模型说引文没直接写明的标「需核对」。
 */
class AnswerReconcilerTest {

    static final String PRINCIPAL = "第一条 甲方向乙方采购包装材料。\n第二条 本合同有效期三年。\n";
    static final String AMEND = "补充协议第一条：任何一方转让本合同权利义务的，须经双方协商一致并签署书面文件。";
    static final String DOC = PRINCIPAL + "补充协议\n" + AMEND + "\n";

    static ExtractionColumn col(String id, String title) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("prompt", title);
        m.put("type", "text");
        return ExtractionColumn.parse(m);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("#13 补充协议新增条款、主合同没有：「原条款」不能是修改条款本身（引文一字不差也不行）")
    void supersededQuoteIsNeverTheAmendingText() {
        ExtractionColumn c = col("assign", "转让限制");
        String raw = "{\"answers\":[{\"id\":\"assign\",\"found\":true,\"value\":{\"text\":\"须经双方协商一致\"},"
                + "\"quotes\":[\"" + AMEND + "\"],\"original\":[\"" + AMEND + "\"],\"reason\":\"补充协议新增转让限制\",\"amends\":true}]}";
        AnswerReconciler.WindowResult r = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(DOC), "zh-CN");
        AnswerReconciler.Candidate cand = r.candidates().get("assign");
        assertNotNull(cand);
        assertTrue(cand.originals().isEmpty(), "the amending text is not an original clause");
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(cand, "docx", Map.of());
        assertEquals("amended", cell.conflict().get("kind"));
        List<Map<String, Object>> old = (List<Map<String, Object>>) cell.conflict().get("quotes");
        assertTrue(old.isEmpty(), "no struck original duplicating the answer quote: " + old);
        assertEquals(AMEND, cell.quotes().get(0).get("text"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("#13 合并路径：模型只引了修改条款，conflict.quotes 不再抄一遍答案引文")
    void reconcileAmendedDoesNotDuplicateQuotes() {
        ExtractionColumn c = col("assign", "转让限制");
        QuoteVerifier v = new QuoteVerifier(DOC);
        AnswerReconciler.Quote amendQ = AnswerReconciler.quote(v.verify(AMEND), 2);
        AnswerReconciler.Candidate a = new AnswerReconciler.Candidate("assign", 2, Map.of("type", "text", "text", "须经双方同意"),
                List.of(amendQ), true, "补充协议新增", "", true, null, List.of(), false);
        AnswerReconciler.Candidate b = new AnswerReconciler.Candidate("assign", 1, Map.of("type", "text", "text", "未限制"),
                List.of(AnswerReconciler.quote(v.verify("本合同有效期三年。"), 1)), true, "", "", false, null, List.of(), false);
        Map<String, List<AnswerReconciler.Candidate>> byCol = Map.of("assign", List.of(b, a));
        Map<String, AnswerReconciler.Quote> ids = new LinkedHashMap<>();
        AnswerReconciler.reconcileUser(List.of(c), byCol, Map.of(), 2, ids);
        String amendId = ids.entrySet().stream().filter(e -> e.getValue() == amendQ).findFirst().orElseThrow().getKey();
        String raw = "{\"answers\":[{\"id\":\"assign\",\"found\":true,\"value\":{\"text\":\"须经双方协商一致\"},\"quoteIds\":[\"" + amendId
                + "\"],\"originalQuoteIds\":[\"" + amendId + "\"],\"reason\":\"补充协议新增\",\"conflict\":{\"kind\":\"amended\",\"note\":\"新增\"}}]}";
        AnswerReconciler.Candidate got = AnswerReconciler.parseReconcile(raw, List.of(c), ids, byCol, "zh-CN").get("assign");
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(got, "docx", Map.of());
        assertEquals(1, cell.quotes().size());
        assertTrue(((List<Map<String, Object>>) cell.conflict().get("quotes")).isEmpty());
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("#13 原条款真在主合同里、是另一段：保留为被修改的原条款，答案引文只放修改后的")
    void realOriginalIsKept() {
        String orig = "第二条 本合同有效期三年。";
        String amend = "补充协议第二条：本合同有效期变更为五年。";
        String doc = "第一条 甲方向乙方采购包装材料。\n" + orig + "\n补充协议\n" + amend + "\n";
        ExtractionColumn c = col("term", "合同期限");
        String raw = "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"五年\"},\"quotes\":[\"" + amend
                + "\"],\"original\":[\"" + orig + "\"],\"reason\":\"补充协议改为五年\",\"amends\":true}]}";
        AnswerReconciler.Candidate cand = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(doc), "zh-CN")
                .candidates().get("term");
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(cand, "docx", Map.of());
        List<Map<String, Object>> old = (List<Map<String, Object>>) cell.conflict().get("quotes");
        assertEquals(1, old.size());
        assertEquals(orig, old.get(0).get("text"));
        assertEquals(amend, cell.quotes().get(0).get("text"));
    }

    @Test
    @DisplayName("#20 结论是「按未约定处理」：服务端不给标题值，按未找到处理，引文留作相关原文")
    void notStatedConclusionHasNoHeadline() {
        String doc = "质量管理体系认证证书\n证书有效期至2027年12月31日。\n";
        ExtractionColumn c = col("term", "合同期限");
        String raw = "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"有效期至2027年12月31日\"},"
                + "\"quotes\":[\"证书有效期至2027年12月31日。\"],\"reason\":\"这是认证证书的有效期，不是合同期限，故按未约定处理\"}]}";
        AnswerReconciler.WindowResult r = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(doc), "zh-CN");
        assertNull(r.candidates().get("term"), "a not-stated conclusion must not produce a headline value");
        assertTrue(r.answered().contains("term"));
        assertNotNull(r.related().get("term"));
    }

    @Test
    @DisplayName("#20 合并路径同样：结论「未约定」= found:false")
    void reconcileNotStatedIsNotFound() {
        ExtractionColumn c = col("term", "合同期限");
        QuoteVerifier v = new QuoteVerifier(DOC);
        AnswerReconciler.Candidate a = new AnswerReconciler.Candidate("term", 1, Map.of("type", "text", "text", "三年"),
                List.of(AnswerReconciler.quote(v.verify("本合同有效期三年。"), 1)), true, "", "", false, null, List.of(), false);
        AnswerReconciler.Candidate b = new AnswerReconciler.Candidate("term", 2, Map.of("type", "text", "text", "五年"),
                List.of(AnswerReconciler.quote(v.verify(AMEND), 2)), true, "", "", false, null, List.of(), false);
        Map<String, List<AnswerReconciler.Candidate>> byCol = Map.of("term", List.of(a, b));
        Map<String, AnswerReconciler.Quote> ids = new LinkedHashMap<>();
        AnswerReconciler.reconcileUser(List.of(c), byCol, Map.of(), 2, ids);
        String raw = "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"未约定\"},\"quoteIds\":[\"q1\"],\"reason\":\"\"}]}";
        Map<String, AnswerReconciler.Candidate> got = AnswerReconciler.parseReconcile(raw, List.of(c), ids, byCol, "zh-CN");
        assertTrue(got.containsKey("term"));
        assertNull(got.get("term"));
    }

    @Test
    @DisplayName("#20 规则不误伤：正面答案里顺带说「其他未作约定」照样是答案")
    void positiveAnswerWithAsideIsKept() {
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "须经对方书面同意"), "第十条要求书面同意；合同其他权利义务的转让未作约定。"));
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "无排他义务"), "明确约定为普通许可"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "2027-12-31"), "Certificate validity, not a contract term, so treated as not stated."));
    }

    @Test
    @DisplayName("#18 适用法律只引了「依据《民法典》订立」的鉴于条款：不算适用法律条款")
    void statuteRecitalIsNotGoverningLaw() {
        String recital = "为此，双方经友好协商，根据《中华人民共和国民法典》及相关法律法规的规定，达成如下条款，以资共同遵守。";
        String recital2 = "依据《中华人民共和国民法典》等法律规定，甲乙双方订立本合同。";
        String doc = recital + "\n" + recital2 + "\n第十九条 本合同适用中华人民共和国法律。\n";
        ExtractionColumn c = col("law", "适用法律");
        QuoteVerifier v = new QuoteVerifier(doc);
        for (String q : List.of(recital, recital2)) {
            String raw = "{\"answers\":[{\"id\":\"law\",\"found\":true,\"value\":{\"text\":\"中华人民共和国法律\"},\"quotes\":[\"" + q
                    + "\"],\"reason\":\"合同援引民法典\"}]}";
            assertNull(AnswerReconciler.parseWindow(raw, List.of(c), 1, v, "zh-CN").candidates().get("law"), q);
        }
        String ok = "{\"answers\":[{\"id\":\"law\",\"found\":true,\"value\":{\"text\":\"中华人民共和国法律\"},"
                + "\"quotes\":[\"第十九条 本合同适用中华人民共和国法律。\"],\"reason\":\"第十九条\"}]}";
        assertNotNull(AnswerReconciler.parseWindow(ok, List.of(c), 1, v, "zh-CN").candidates().get("law"));
        // 别的列引同一句鉴于条款不受影响
        ExtractionColumn other = col("basis", "订立依据");
        String raw = "{\"answers\":[{\"id\":\"basis\",\"found\":true,\"value\":{\"text\":\"民法典\"},\"quotes\":[\"" + recital + "\"],\"reason\":\"前言\"}]}";
        assertNotNull(AnswerReconciler.parseWindow(raw, List.of(other), 1, v, "zh-CN").candidates().get("basis"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("模型说引文没有直接写明答案（direct:false）：value.check 带上宿主的一句话，格子标需核对")
    void indirectAnswerIsFlagged() {
        String doc = "第十条 甲方控股股东变更的，视为甲方转让本合同，应事先取得乙方书面同意。\n";
        ExtractionColumn c = col("coc", "控制权变更");
        String raw = "{\"answers\":[{\"id\":\"coc\",\"found\":true,\"value\":{\"text\":\"视为转让，须经乙方同意\"},"
                + "\"quotes\":[\"甲方控股股东变更的，视为甲方转让本合同，应事先取得乙方书面同意。\"],\"reason\":\"第十条\",\"direct\":false}]}";
        AnswerReconciler.Candidate cand = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc");
        assertTrue(cand.doubtful());
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(cand, "docx", Map.of(), "请核对");
        assertEquals("请核对", ((Map<String, Object>) cell.value().get("check")).get("note"));
        String direct = raw.replace("\"direct\":false", "\"direct\":true");
        AnswerReconciler.Candidate ok = AnswerReconciler.parseWindow(direct, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc");
        assertNull(AnswerReconciler.clauseCell(ok, "docx", Map.of(), "请核对").value().get("check"));
        String inferred = raw.replace("\"direct\":false", "\"support\":\"inferred\"");
        assertTrue(AnswerReconciler.parseWindow(inferred, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc").doubtful());
        String stated = raw.replace("\"direct\":false", "\"support\":\"stated\"");
        assertFalse(AnswerReconciler.parseWindow(stated, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc").doubtful());
        // 答案自己说「隐含」限制（film #19 的写法）：同样标需核对
        String implied = stated.replace("\"reason\":\"第十条\"", "\"reason\":\"第十条隐含未经同意不得转让\"");
        assertTrue(AnswerReconciler.parseWindow(implied, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc").doubtful());
        // film #16：标题值自己加了条款没写的后果「否则可能构成违约」
        String breach = stated.replace("\"text\":\"视为转让，须经乙方同意\"", "\"text\":\"视为转让，须经乙方同意；否则可能构成违约\"");
        assertTrue(AnswerReconciler.parseWindow(breach, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc").doubtful());
        // 「或许可」是「或 许可」，不是猜测
        String licence = stated.replace("\"reason\":\"第十条\"", "\"reason\":\"甲方可自行实施或许可第三方\"");
        assertFalse(AnswerReconciler.parseWindow(licence, List.of(c), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("coc").doubtful());
    }

    @Test
    @DisplayName("#19 转让限制只引了「股东结构变化视为转让」：那是控制权变更，不当作转让限制；控制权变更列照常")
    void deemedAssignmentIsNotAnAssignmentRestriction() {
        String clause = "甲方的股东结构发生重大变化（即直接或间接持有甲方三分之一以上股权的股东发生变更）的，视为甲方转让本合同，应事先取得乙方的书面同意。";
        String doc = "第十条 主体变更视为转让\n" + clause + "\n";
        QuoteVerifier v = new QuoteVerifier(doc);
        String raw = "{\"answers\":[{\"id\":\"%s\",\"found\":true,\"value\":{\"text\":\"须经乙方书面同意\"},\"quotes\":[\"" + clause
                + "\"],\"reason\":\"第十条\"}]}";
        assertNull(AnswerReconciler.parseWindow(raw.formatted("assign"), List.of(col("assign", "转让限制")), 1, v, "zh-CN").candidates().get("assign"));
        assertNotNull(AnswerReconciler.parseWindow(raw.formatted("coc"), List.of(col("coc", "控制权变更")), 1, v, "zh-CN").candidates().get("coc"));
    }

    @Test
    @DisplayName("#20 变体：理由说「不视为合同期限」「not a contract term」同样按未约定；标题值里夹着「未约定……」的标需核对")
    void moreNotStatedForms() {
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "有效期至2028年12月31日"), "许可证自身的有效期不是合同期限，因此不视为合同期限。"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "valid until 2028"), "The permit's validity is not a contract term."));
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "三年"), "第二条约定合同期限三年"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "2008年9月1日起至2058年8月31日止"), "本文件为不动产权证书，使用期限是证书载明的权利期限，非合同期限。"));
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "须书面同意"), "除非合同约定另有例外，转让须经书面同意"));
        // film #17：判决书转述别的合同的管辖条款
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼，由原告住所地人民法院管辖"), "判决书引用了合同中的争议解决条款，约定由原告住所地人民法院管辖。"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "courts of Singapore"), "The letter quotes the supply agreement's dispute clause."));
        String doc = "第五条 任一方可将收款权转让给第三方，但应书面通知对方。\n";
        String raw = "{\"answers\":[{\"id\":\"a\",\"found\":true,\"value\":{\"text\":\"仅收款权可转让；未约定其他权利义务的转让\"},"
                + "\"quotes\":[\"任一方可将收款权转让给第三方，但应书面通知对方。\"],\"reason\":\"第五条\",\"support\":\"stated\"}]}";
        assertTrue(AnswerReconciler.parseWindow(raw, List.of(col("a", "转让限制")), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("a").doubtful());
    }

    @Test
    @DisplayName("引文键名写错（实测 \"queries\"）或给成字符串：照样核验，不让一条照抄的条款变成「引文未核验」")
    void misnamedQuotesKeyStillVerifies() {
        String clause = "本合同适用中华人民共和国法律（为本合同之目的，不包括香港特别行政区、澳门特别行政区及台湾地区法律）。";
        QuoteVerifier v = new QuoteVerifier("第十八条 其他约定\n" + clause + "\n");
        ExtractionColumn c = col("law", "适用法律");
        for (String key : List.of("\"queries\":[\"" + clause + "\"]", "\"quotes\":\"" + clause + "\"")) {
            String raw = "{\"answers\":[{\"id\":\"law\",\"found\":true,\"value\":{\"text\":\"中华人民共和国法律\"}," + key + ",\"reason\":\"第十八条\"}]}";
            AnswerReconciler.Candidate cand = AnswerReconciler.parseWindow(raw, List.of(c), 1, v, "zh-CN").candidates().get("law");
            assertTrue(cand.verified(), key);
            assertEquals(clause, cand.quotes().get(0).text());
        }
    }
}
