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
    @DisplayName("#20 变体：理由说「不视为合同期限」「not a contract term」同样按未约定；标题值里夹着「未约定其他……」而引文写明了答案的不标需核对（film round 2 #10）")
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
        assertFalse(AnswerReconciler.parseWindow(raw, List.of(col("a", "转让限制")), 1, new QuoteVerifier(doc), "zh-CN").candidates().get("a").doubtful());
    }

    static boolean doubtful(String doc, String title, String text, String quote, String reason) {
        String raw = "{\"answers\":[{\"id\":\"a\",\"found\":true,\"value\":{\"text\":\"" + text + "\"},\"quotes\":[\"" + quote
                + "\"],\"reason\":\"" + reason + "\",\"support\":\"stated\"}]}";
        AnswerReconciler.Candidate c = AnswerReconciler.parseWindow(raw, List.of(col("a", title)), 1, new QuoteVerifier(doc), "zh-CN")
                .candidates().get("a");
        assertNotNull(c, "candidate kept");
        return c.doubtful();
    }

    @Test
    @DisplayName("film round 2 #10：引文原样写着答案的不标需核对；拿相邻话题的条款作答（说这一问未约定、引文又没有这一问的字眼）、「通常为」「应为」的猜测照样标")
    void needsCheckOnlyWhenTheAnswerGoesBeyondTheQuote() {
        // CJ-ZL-2023-003：引文正是答案，后面补一句「未约定甲方转让限制」
        String lease = "第十九条 未经甲方书面同意，乙方不得将租赁物转租、分租或转让承租权。";
        assertFalse(doubtful(lease, "转让限制", "未经甲方书面同意，乙方不得将租赁物转租、分租或转让承租权。未约定甲方转让限制或一般合同权利义务转让。",
                "未经甲方书面同意，乙方不得将租赁物转租、分租或转让承租权。", "第十九条仅限制乙方转租、分租及转让承租权，未涉及甲方转让。"));
        // 劳动合同期限：日期都在引文里，「未约定自动续期」不算推断
        String labour = "第一条 本合同为固定期限劳动合同，期限自2020年9月1日起至2023年8月31日止，其中试用期为三个月。";
        assertFalse(doubtful(labour, "合同期限", "固定期限，自2020年9月1日起至2023年8月31日止，试用期三个月；未约定自动续期",
                "本合同为固定期限劳动合同，期限自2020年9月1日起至2023年8月31日止，其中试用期为三个月。", "第一条明确约定了合同起止日期"));
        // 生效日取自首部、引文里没有这个日期，但期限本身写在引文里（CJ-WL-2021-001）：如实作答，不标
        String term = "签署日期：2021年7月4日\n第十条 本合同自双方签字盖章之日起生效，有效期三年。";
        assertFalse(doubtful(term, "合同期限", "自2021年7月4日起生效，有效期三年；未约定自动续期。", "本合同自双方签字盖章之日起生效，有效期三年。", "第十条"));
        // 英文合同：不按中文标题比
        String en = "4.2 Late payments bear interest at 1.5% per month.";
        assertFalse(doubtful(en, "违约金", "逾期付款按每月1.5%计息；未约定违约金上限", "Late payments bear interest at 1.5% per month.", "4.2"));

        // CJ-DG-2021-007：答案自己说期限「未约定」，引文只有生效条款（没有「期限」二字）：拿生效日充当期限
        String oem = "甲方：博睿日化科技 签署日期：2021年2月5日\n第十八条 本合同自双方签字盖章之日起生效。";
        assertTrue(doubtful(oem, "合同期限", "合同自2021年2月5日生效，未约定终止日期或期限长度，亦无自动续期条款。",
                "本合同自双方签字盖章之日起生效。", "第十八条约定合同自签字盖章之日生效，首部载明签署日期为2021年2月5日"));
        // CJ-XK-2020-008：专利使用范围拿来答转让限制，答案自己说转让「未明确约定」，引文一个「转让」都没有
        String xk = "第六条 未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品。";
        assertTrue(doubtful(xk, "转让限制", "未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品；但合同未明确约定权利义务整体转让的限制。",
                "未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品。", "合同仅限制许可专利的使用范围"));
        // 引文里有「转让」：同样的说法不标（CJ-WL-2021-002）
        String wl = "第十六条 任何一方可将其在本合同项下的应收账款债权转让给第三方，但应在转让后五个工作日内书面通知对方。";
        assertFalse(doubtful(wl, "转让限制", "任何一方可将应收账款债权转让给第三方，但应在转让后五个工作日内书面通知对方。合同权利义务的整体转让未作约定。",
                "任何一方可将其在本合同项下的应收账款债权转让给第三方，但应在转让后五个工作日内书面通知对方。", "第十六条"));
        // 模型自己补的猜测
        String arb = "第十二条 协商不成的，提交常州仲裁委员会仲裁。";
        assertTrue(doubtful(arb, "争议解决", "仲裁，常州仲裁委员会，仲裁地未明确说明但应为常州。", "协商不成的，提交常州仲裁委员会仲裁。", "第十二条"));
        assertTrue(doubtful(arb, "争议解决", "仲裁；常州仲裁委员会；仲裁地未明确写明，但通常为仲裁机构所在地。", "协商不成的，提交常州仲裁委员会仲裁。", "第十二条"));
        String cg = "第十八条 甲方在本合同项下的权利义务，非经乙方书面认可，不得由他人承继或承接。";
        assertTrue(doubtful(cg, "转让限制", "甲方转让须经乙方书面认可。乙方未明确约定，但根据上下文，乙方的转让未作限制。",
                "甲方在本合同项下的权利义务，非经乙方书面认可，不得由他人承继或承接。", "第十八条"));
    }

    @Test
    @DisplayName("PR #2416 复核 #2：「双方」「各方」「一方」不当子项；当事方/其他/例外只在「未约定」紧后才算子项；「有效期」与「期限」同义")
    void offTopicChinesePartyWordsAndSynonyms() {
        String effective = "本合同自双方签字盖章之日起生效。";
        // 复核原句
        assertTrue(AnswerReconciler.offTopic("合同期限", "合同自2021年2月5日生效，双方未约定合同期限。", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "自双方签字盖章之日起生效，期限未约定。", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "合同自2021年2月5日生效，有效期未约定。", effective));
        // 复核探针里的其余说法
        assertTrue(AnswerReconciler.offTopic("合同期限", "合同自2021年2月5日生效，未约定终止日期或期限长度。", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "合同自2021年2月5日生效，合同期限未约定。", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "自2021年2月5日起生效（未约定期限）", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "自2021年2月5日起生效，期限：未约定", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "自甲乙双方签字盖章之日起生效；未约定合同期限。", effective));
        String xk = "未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品。";
        assertTrue(AnswerReconciler.offTopic("转让限制", "乙方不得将许可专利用于其他产品，但未明确约定合同转让限制。", xk));
        // 当事方紧跟在「未约定」后面：如实交代某一方没写，不标
        assertFalse(AnswerReconciler.offTopic("转让限制", "乙方不得将许可专利用于其他产品；未明确约定乙方转让本合同的限制。", xk));
        assertFalse(AnswerReconciler.offTopic("控制权变更", "未约定控制权变更，但甲方股东变更的需通知乙方。", "甲方股东变更的，应书面通知乙方。"));
        // 引文里有同义说法（有效期 / 承继）：这一问有着落，不标
        assertFalse(AnswerReconciler.offTopic("合同期限", "有效期三年；期限届满后的续期未约定。", "本合同自双方签字盖章之日起生效，有效期三年。"));
        assertFalse(AnswerReconciler.offTopic("转让限制", "甲方权利义务非经乙方书面认可不得转让；未约定乙方的转让限制或例外。",
                "甲方在本合同项下的权利义务，非经乙方书面认可，不得由他人承继或承接。"));
    }

    @Test
    @DisplayName("film round 2 的四处真可疑（回放原答案）仍标需核对")
    void roundTwoRealDoubtsStayFlagged() {
        String effective = "本合同自双方法定代表人或授权代表签字并加盖公章之日起生效。";
        assertTrue(doubtful(effective + "\n本合同由甲乙双方于2021年2月5日在江苏省常州市签订。", "合同期限",
                "合同自2021年2月5日生效，未约定终止日期或期限长度，亦无自动续期条款。", effective,
                "第十八条约定合同自签字盖章之日生效，合同首部载明签署日期为2021年2月5日，但未约定合同期限长度或终止日期，也无自动续期规定。"));
        assertTrue(doubtful(effective, "合同期限", "自2021年10月6日起生效，未约定终止日期或期限长度。", effective,
                "合同约定了生效日期（2021年10月6日签署），但未约定合同期限长度或终止日期，因此仅知道生效日。"));
        assertTrue(doubtful(effective, "合同期限", "合同自2019年2月15日签字盖章之日起生效，未约定终止日期或期限长度，亦无自动续期条款。", effective,
                "合同第十八条仅约定了生效条件（签字盖章之日即2019年2月15日生效），未约定合同期限长度、终止日期或自动续期。"));
        String xk = "未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品。";
        assertTrue(doubtful(xk, "转让限制", "未经甲方书面同意，乙方不得将许可专利用于许可产品以外的其他产品；但合同未明确约定权利义务整体转让的限制。", xk,
                "合同仅限制许可专利的使用范围，未规定合同权利义务的转让。"));
    }

    @Test
    @DisplayName("PR #2416 复核 #3：英文合同也查拿相邻话题作答（中文或英文标题都行）；引文有这一问的英文说法、或标题认不出话题时不标")
    void offTopicEnglishSources() {
        String effective = "This Agreement shall become effective upon signature by both parties.";
        assertTrue(AnswerReconciler.offTopic("合同期限", "自双方签署之日起生效，未约定合同期限。", effective));
        assertTrue(AnswerReconciler.offTopic("Contract term", "Effective upon signature; the term is not specified.", effective));
        assertTrue(AnswerReconciler.offTopic("合同期限", "Effective upon signature; the agreement does not specify a term.", effective));
        String fieldOfUse = "The Licensee shall not use the Licensed Patents for any product other than the Licensed Products.";
        assertTrue(AnswerReconciler.offTopic("转让限制", "被许可方不得将专利用于许可产品以外；未明确约定合同转让限制。", fieldOfUse));
        assertTrue(AnswerReconciler.offTopic("Assignment", "Field-of-use limit only; assignment of the agreement is not addressed.", fieldOfUse));
        // 引文里有这一问的英文说法：不标
        assertFalse(AnswerReconciler.offTopic("合同期限", "三年；续期未约定。", "This Agreement has a term of three years from the Effective Date."));
        assertFalse(AnswerReconciler.offTopic("转让限制", "须经对方书面同意方可转让；向关联方转让未约定。",
                "Neither party may assign this Agreement without the prior written consent of the other party."));
        assertFalse(AnswerReconciler.offTopic("Governing law", "English law; choice of forum is not specified.", "This Agreement is governed by the laws of England."));
        // 某一方、例外没写：子项，不标
        assertFalse(AnswerReconciler.offTopic("Assignment", "Field-of-use limit; assignment by the Licensor is not addressed.", fieldOfUse));
        // 认不出话题的标题：不判断
        assertFalse(AnswerReconciler.offTopic("签署日期", "签署日期未约定。", effective));
        // 原有正例：逾期利息作违约金答案，「违约金上限未约定」不标
        assertFalse(AnswerReconciler.offTopic("违约金", "逾期付款按每月1.5%计息；未约定违约金上限", "Late payments bear interest at 1.5% per month."));
        // 经 parseWindow 整条路径
        assertTrue(doubtful(effective, "合同期限", "自双方签署之日起生效，未约定合同期限。", effective, "Clause 12"));
    }

    @Test
    @DisplayName("PR #2416 第二轮复核 #3：英文按句号分句；子项词只认紧跟在 not stated 之后或写在没写的那一项里，「in this customer order form」不算子项")
    void offTopicEnglishSentencesAndAnchoredSubPoints() {
        // 前一句已答出三年，后一句说提前终止权没写：子项，不标
        assertFalse(AnswerReconciler.offTopic("Term", "The agreement has a 3-year term. Early termination rights are not specified.",
                "This Agreement shall remain in force for three (3) years from the Effective Date."));
        // 期限本身没写，customer 只是出处：标
        String orderForm = "This Order Form is effective as of the date of the last signature below.";
        assertTrue(AnswerReconciler.offTopic("Term", "The term is not stated in this customer order form.", orderForm));
        assertTrue(AnswerReconciler.offTopic("Term", "Effective on signature. The term is not stated in this customer order form.", orderForm));
        // 句号切开后，前一句的期限字眼不再连到后一句的「not specified」
        assertFalse(AnswerReconciler.offTopic("Term", "Three-year term. Renewal is not specified.", orderForm));
        // 子项紧跟在 not stated 之后：不标
        assertFalse(AnswerReconciler.offTopic("Assignment", "Field-of-use limit only. The agreement does not address any exceptions to assignment.",
                "The Licensee shall not use the Licensed Patents for any product other than the Licensed Products."));
        // 小数点不分句
        assertFalse(AnswerReconciler.offTopic("违约金", "Interest at 1.5% per month; a cap is not specified.", "Late payments bear interest at 1.5% per month."));
        // 标题本身问终止时，「termination is not addressed」就是这一问没写
        assertTrue(AnswerReconciler.offTopic("Termination", "Effective on signature. Termination is not addressed.", orderForm));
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

    @Test
    @DisplayName("review-2409 #1：援引、提及别的合同条款或「非本协议约定的用途」的正面答案不是「未约定」；原有的未约定写法照样认")
    void positiveAnswersCitingOtherTermsAreKept() {
        List<String> wrong = new java.util.ArrayList<>();
        for (String reason : List.of(
                "补充协议第二条援引主合同第五条约定，将转让改为须书面同意",
                "工作说明书第3条援引了框架协议的争议解决条款，约定提交北京仲裁委员会仲裁",
                "乙方不得将资料用于非本协议约定的用途",
                "超出部分不属于本合同约定的服务范围",
                "The amendment refers to the Principal Agreement's assignment clause and requires consent.",
                "Clause 2 of the SOW cites the Master Agreement's governing law provision, English law.")) {
            if (AnswerReconciler.concludesNotStated(Map.of("text", "x"), reason)) wrong.add("silenced: " + reason);
        }
        for (String reason : List.of(
                "这是认证证书的有效期，不是合同期限，故按未约定处理",
                "许可证自身的有效期不是合同期限，因此不视为合同期限。",
                "本文件为不动产权证书，使用期限是证书载明的权利期限，非合同期限。",
                "判决书引用了合同中的争议解决条款，约定由原告住所地人民法院管辖。",
                "The letter quotes the supply agreement's dispute clause.",
                "The permit's validity is not a contract term.",
                "Certificate validity, not a contract term, so treated as not stated.")) {
            if (!AnswerReconciler.concludesNotStated(Map.of("text", "x"), reason)) wrong.add("missed: " + reason);
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    @DisplayName("review-2409 #2：同一段引文既有一般转让限制又有「控股股东变更视为转让」：转让限制照常作答；只有视为转让的仍不算")
    void generalRestrictionWithDeemedClauseIsKept() {
        ExtractionColumn c = col("assign", "转让限制");
        String zh = "未经对方书面同意，任何一方不得转让本合同项下的权利义务。一方控股股东变更的，视为转让。";
        String en = "Neither Party may assign this Agreement without the prior written consent of the other Party. Any change of control of a Party shall be deemed an assignment.";
        String pureZh = "甲方控股股东变更的，视为甲方转让本合同，应事先取得乙方的书面同意。";
        String pureEn = "Any change of control of a Party shall be deemed an assignment of this Agreement.";
        QuoteVerifier v = new QuoteVerifier(zh + "\n" + en + "\n" + pureZh + "\n" + pureEn + "\n");
        String raw = "{\"answers\":[{\"id\":\"assign\",\"found\":true,\"value\":{\"text\":\"须经书面同意\"},\"quotes\":[\"%s\"],\"reason\":\"第十条\"}]}";
        for (String q : List.of(zh, en)) {
            assertNotNull(AnswerReconciler.parseWindow(raw.formatted(q), List.of(c), 1, v, "zh-CN").candidates().get("assign"), q);
        }
        for (String q : List.of(pureZh, pureEn)) {
            assertNull(AnswerReconciler.parseWindow(raw.formatted(q), List.of(c), 1, v, "zh-CN").candidates().get("assign"), q);
        }
    }

    static final String ORIG3 = "第二条 本合同有效期三年。";
    static final String AMEND3 = "补充协议第二条：本合同有效期变更为五年。";
    static final String DOC3 = "第一条 甲方向乙方采购包装材料。\n" + ORIG3 + "\n补充协议\n" + AMEND3 + "\n";

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("review-2409 #3 单窗口：原条款同时列在 quotes 与 original：认作原条款，答案引文只留修改后的")
    void originalCitedInBothPlacesSingleWindow() {
        ExtractionColumn c = col("term", "合同期限");
        String raw = "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"五年\"},\"quotes\":[\"" + AMEND3 + "\",\"" + ORIG3
                + "\"],\"original\":[\"" + ORIG3 + "\"],\"reason\":\"补充协议改为五年\",\"amends\":true}]}";
        AnswerReconciler.Candidate cand = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(DOC3), "zh-CN")
                .candidates().get("term");
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(cand, "docx", Map.of());
        List<Map<String, Object>> old = (List<Map<String, Object>>) cell.conflict().get("quotes");
        assertEquals(1, old.size(), "original wording lost: " + old);
        assertEquals(ORIG3, old.get(0).get("text"));
        assertEquals(1, cell.quotes().size(), "superseded wording still cited as evidence: " + cell.quotes());
        assertEquals(AMEND3, cell.quotes().get(0).get("text"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("review-2409 #3 合并：同一编号既在 quoteIds 又在 originalQuoteIds：认作原条款并从答案引文里拿掉")
    void originalCitedInBothPlacesMerge() {
        ExtractionColumn c = col("term", "合同期限");
        QuoteVerifier v = new QuoteVerifier(DOC3);
        AnswerReconciler.Quote origQ = AnswerReconciler.quote(v.verify(ORIG3), 1);
        AnswerReconciler.Quote amendQ = AnswerReconciler.quote(v.verify(AMEND3), 2);
        AnswerReconciler.Candidate a = new AnswerReconciler.Candidate("term", 1, Map.of("type", "text", "text", "三年"),
                List.of(origQ), true, "", "", false, null, List.of(), false);
        AnswerReconciler.Candidate b = new AnswerReconciler.Candidate("term", 2, Map.of("type", "text", "text", "五年"),
                List.of(amendQ), true, "补充协议改为五年", "", true, null, List.of(), false);
        Map<String, List<AnswerReconciler.Candidate>> byCol = Map.of("term", List.of(a, b));
        Map<String, AnswerReconciler.Quote> ids = new LinkedHashMap<>();
        AnswerReconciler.reconcileUser(List.of(c), byCol, Map.of(), 2, ids);
        String origId = ids.entrySet().stream().filter(e -> e.getValue() == origQ).findFirst().orElseThrow().getKey();
        String amendId = ids.entrySet().stream().filter(e -> e.getValue() == amendQ).findFirst().orElseThrow().getKey();
        String raw = "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"五年\"},\"quoteIds\":[\"" + amendId + "\",\"" + origId
                + "\"],\"originalQuoteIds\":[\"" + origId + "\"],\"reason\":\"补充协议改为五年\",\"conflict\":{\"kind\":\"amended\",\"note\":\"改期限\"}}]}";
        AnswerReconciler.Candidate got = AnswerReconciler.parseReconcile(raw, List.of(c), ids, byCol, "zh-CN").get("term");
        AnswerReconciler.Cell cell = AnswerReconciler.clauseCell(got, "docx", Map.of());
        List<Map<String, Object>> old = (List<Map<String, Object>>) cell.conflict().get("quotes");
        assertEquals(1, old.size(), "original wording lost: " + old);
        assertEquals(ORIG3, old.get(0).get("text"));
        assertEquals(1, cell.quotes().size(), "superseded wording still cited as evidence: " + cell.quotes());
        assertEquals(AMEND3, cell.quotes().get(0).get("text"));
    }

    @Test
    @DisplayName("review-2409 #6：「推定」「implied」本来就在引文里（照抄条款）：不标需核对；引文里没有的照样标")
    void impliedWordFromTheQuoteIsNotAnInference() {
        String zh = "甲方收货后十日内未提出异议的，推定验收合格。";
        String en = "All implied warranties are excluded.";
        QuoteVerifier v = new QuoteVerifier(zh + "\n" + en + "\n");
        ExtractionColumn c = col("acc", "验收");
        String raw = "{\"answers\":[{\"id\":\"acc\",\"found\":true,\"value\":{\"text\":\"%s\"},\"quotes\":[\"%s\"],\"reason\":\"第五条\",\"support\":\"stated\"}]}";
        assertFalse(AnswerReconciler.parseWindow(raw.formatted("十日内未提出异议的，推定验收合格", zh), List.of(c), 1, v, "zh-CN")
                .candidates().get("acc").doubtful());
        assertFalse(AnswerReconciler.parseWindow(raw.formatted("All implied warranties are excluded", en), List.of(c), 1, v, "zh-CN")
                .candidates().get("acc").doubtful());
        // 引文里没有这个词：答案是推出来的，照样标
        assertTrue(AnswerReconciler.parseWindow(raw.formatted("隐含须经同意", zh), List.of(c), 1, v, "zh-CN")
                .candidates().get("acc").doubtful());
        assertTrue(AnswerReconciler.parseWindow(raw.formatted("warranties are implied", zh), List.of(c), 1, v, "zh-CN")
                .candidates().get("acc").doubtful());
    }

    @Test
    @DisplayName("film round 3 #4：判决书「引述」别的合同的争议解决条款、且理由说明不是本文件（判决书）的条款，按未约定处理")
    void judgmentQuotingContractForumIsNotStated() {
        String doc = "江苏省常州市武进区人民法院民事判决书（模拟）\n"
                + "原告与被告签订的《产品购销合同》第十五条约定，因合同产生的争议由原告住所地人民法院管辖，本院依法对本案享有管辖权。\n";
        ExtractionColumn c = col("forum", "争议解决");
        String reason = "判决书引述了《产品购销合同》的争议解决条款，但该条款属于合同而非判决书本身的条款，因此根据规则10，该条款不是本文件（判决书）的条款。";
        String raw = "{\"answers\":[{\"id\":\"forum\",\"found\":true,\"value\":{\"text\":\"诉讼，由原告住所地人民法院管辖。\"},"
                + "\"quotes\":[\"原告与被告签订的《产品购销合同》第十五条约定，因合同产生的争议由原告住所地人民法院管辖\"],"
                + "\"reason\":\"" + reason + "\",\"support\":\"stated\"}]}";
        AnswerReconciler.WindowResult r = AnswerReconciler.parseWindow(raw, List.of(c), 1, new QuoteVerifier(doc), "zh-CN");
        assertNull(r.candidates().get("forum"), "court judgment quoting another contract's forum must not produce a clause answer");
        assertNotNull(r.related().get("forum"));
        // 单独测试 Branch 1（非本文件/判决书/律师函/调解书本身的条款，及英文同义表述）
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼"), "该条款并非本文件（判决书）的条款。"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼"), "该管辖约定属于合同而非律师函本身的条款，故无管辖约定"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼"), "并非调解书本身的条款。"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "court"), "This is not the judgment's own clause."));
        // 单独测试 Branch 2（仅出现「判决书引述/述及…合同…约定」，不含 Branch 1 句式）
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼"), "判决书引述了原告、被告签订的《产品购销合同》第十五条关于争议解决的约定。"));
        assertTrue(AnswerReconciler.concludesNotStated(Map.of("text", "诉讼"), "函件述及了采购合同第十条的管辖条款。"));
        // 负例：补充协议援引主合同，以及跨逗号的正面合同理由（裁决/通知书未提及某项，适用本合同约定）不得误杀
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "仲裁"), "补充协议引述了主合同第十五条的争议解决条款并适用仲裁。"));
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "仲裁"), "第十八条约定提交北京仲裁委员会仲裁，仲裁裁决未提及费用分担的，适用本合同第二十条的费用分担约定。"));
        assertFalse(AnswerReconciler.concludesNotStated(Map.of("text", "三年"), "本合同约定，如变更通知书未提及生效日期，按原合同第三条关于履行期限的约定执行。"));
    }

    @Test
    @DisplayName("film round 3 #6：多条违约金条款准确汇总「双方均可能承担违约金」不误标需核对；臆测后果「否则，甲方可能承担违约责任」仍标")
    void multiClausePenaltySummaryNotSpuriouslyFlagged() {
        String q1 = "甲方逾期付款的，每逾期一日，应按逾期金额的万分之三向乙方支付违约金，但违约金总额不超过逾期金额的百分之十。";
        String q2 = "一方未按本合同约定履行义务的，另一方有权书面通知其在十五日内纠正；逾期未纠正的，违约方应按本合同总价款的百分之五支付违约金。";
        String q3 = "货物在乙方责任期间发生毁损、灭失的，乙方按货物发票价值赔偿，单票赔偿不超过人民币1,000,000元。";
        String doc = "第六条 " + q1 + "\n第十二条 " + q2 + "\n第三条 " + q3 + "\n";
        ExtractionColumn c = col("penalty", "违约金");
        String ok = "{\"answers\":[{\"id\":\"penalty\",\"found\":true,"
                + "\"value\":{\"text\":\"甲方逾期付款:每日万分之三,上限逾期金额10%;一般违约:合同总价款5%;货损赔偿:发票价值,单票上限1,000,000元\"},"
                + "\"quotes\":[\"" + q1 + "\",\"" + q2 + "\",\"" + q3 + "\"],"
                + "\"reason\":\"合同第六条约定甲方逾期付款违约金为每日万分之三、上限逾期金额10%；第十二条约定一般违约按合同总价款5%支付违约金；第三条约定乙方货损赔偿按发票价值、单票上限1,000,000元；双方均可能承担违约金。\","
                + "\"support\":\"stated\"}]}";
        AnswerReconciler.Candidate cand = AnswerReconciler.parseWindow(ok, List.of(c), 1, new QuoteVerifier(doc), "zh-CN")
                .candidates().get("penalty");
        assertNotNull(cand);
        assertFalse(cand.doubtful(), "accurate multi-clause penalty summary should not be flagged needs-check");
        // 引文没写的臆测后果（无逗号、带逗号、带主语）仍须标需核对
        for (String spec : List.of("逾期不改否则可能承担违约责任。", "须经书面同意，否则，可能承担违约责任。", "须经书面同意，否则，甲方可能承担违约责任。")) {
            String speculative = ok.replace("双方均可能承担违约金。", spec);
            assertTrue(AnswerReconciler.parseWindow(speculative, List.of(c), 1, new QuoteVerifier(doc), "zh-CN")
                    .candidates().get("penalty").doubtful(), spec);
        }
    }
}
