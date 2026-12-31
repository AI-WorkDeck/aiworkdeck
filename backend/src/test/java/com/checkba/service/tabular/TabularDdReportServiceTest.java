// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class TabularDdReportServiceTest {

    private static TabularTableSnapshot richSnapshot() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需要对方同意", "yesno", 0, ""),
                new TabularTableSnapshot.ColumnDef("q2", "排他限制", "是否存在排他义务", "text", 1, ""),
                new TabularTableSnapshot.ColumnDef("q3", "违约金上限", "违约责任上限", "amount", 2, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = List.of(
                new TabularTableSnapshot.RowEntry(101L, "CJ-CG-2019-006 战略采购框架协议.docx",
                        "01 重大采购合同/CJ-CG-2019-006 战略采购框架协议.docx", "01 重大采购合同", 0, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(102L, "CJ-XS-2021-012 区域独家经销协议.docx",
                        "02 销售与经销/CJ-XS-2021-012 区域独家经销协议.docx", "02 销售与经销", 1, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(103L, "补充协议扫描件.pdf",
                        "01 重大采购合同/补充协议扫描件.pdf", "01 重大采购合同", 2, false, "unreadable", 0, "no_text_layer", "扫描件未开启 OCR")
        );

        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        cells.put("101:q1", new TabularTableSnapshot.EffectiveCell(
                101L, "q1", "是", "是", "实际控制人发生变更须提前 30 日取得甲方书面同意，否则甲方有权单方解除。",
                "clause", "edited", true, true, false, false, false,
                "red", "交割前须取得甲方书面豁免函",
                List.of(new TabularTableSnapshot.QuoteRef("第十二条 若乙方控股股东或实际控制人发生变更，须提前三十日书面通知并取得甲方书面同意。", "docx", null, "第十二条", 1)),
                List.of(), "", ""));
        cells.put("101:q2", new TabularTableSnapshot.EffectiveCell(
                101L, "q2", "无排他限制", "无排他限制", "合同未约定排他义务。",
                "silent", "confirmed", true, false, true, false, false,
                "green", "", List.of(), List.of(), "", ""));
        cells.put("101:q3", new TabularTableSnapshot.EffectiveCell(
                101L, "q3", "年度采购总额 20%", "年度采购总额 20%", "约定违约金上限为年度采购总额的 20%。",
                "clause", "confirmed", true, false, true, false, false,
                "none", "", List.of(new TabularTableSnapshot.QuoteRef("第十五条 任一方违约金累计不超过上一年度采购总额的百分之二十。", "docx", null, "第十五条", 1)),
                List.of(), "", ""));

        cells.put("102:q1", new TabularTableSnapshot.EffectiveCell(
                102L, "q1", "未约定", "未约定", "全文未见控制权变更条款。",
                "silent", "confirmed", true, false, true, false, false,
                "none", "", List.of(), List.of(), "", ""));
        cells.put("102:q2", new TabularTableSnapshot.EffectiveCell(
                102L, "q2", "华东地区 3 年独家经销", "华东地区 3 年独家经销", "存在地域排他限制，剩余期限超过两年。",
                "clause", "check", false, false, false, false, true,
                "amber", "需与业务方确认排他边界及豁免可行性",
                List.of(new TabularTableSnapshot.QuoteRef("第四条 乙方在华东五省享有三年独家经销权，甲方不得另行授权第三方。", "docx", null, "第四条", 1)),
                List.of(), "", ""));
        cells.put("102:q3", new TabularTableSnapshot.EffectiveCell(
                102L, "q3", "人民币 500 万元", "人民币 500 万元", "约定定额违约金。",
                "clause", "todo", false, false, false, false, false,
                "none", "", List.of(), List.of(), "", ""));

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                3, 2, 0, 1, 0, 0, 0, 9, 3, 1, 1, 1, 1, 1, 1, 1,
                List.of(new TabularTableSnapshot.UnreadableFile(
                        103L, "补充协议扫描件.pdf", "01 重大采购合同/补充协议扫描件.pdf", "01 重大采购合同",
                        "unreadable", "no_text_layer", "扫描件未开启 OCR")));

        return new TabularTableSnapshot("tabular-review", 1L, "tbl1", "星海项目重大合同审阅表", 5L, "2026-12-19T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);
    }

    @Test
    void buildsHouseCompliantChineseDdReportWithZeroMarkdownLeakage() throws Exception {
        TabularDdReportService service = new TabularDdReportService(null, null, null, null, null);
        TabularTableSnapshot snap = richSnapshot();
        byte[] bytes = service.buildReportBytes(
                snap,
                new TabularDdReportService.ReportOptions("all", "zh-CN", List.of(), "尽调报告", "", false),
                "**重点提示**：本次核查发现 1 项高风险红旗条款与 1 项排他限制风险，建议交割前推进书面同意函。\n## 建议安排\n另有一份扫描件因未开启 OCR 尚未读取，请补做扫描件识别。");

        assertTrue(bytes.length > 2000);

        String dumpPath = System.getenv("TABULAR_DD_DUMP");
        if (dumpPath != null && !dumpPath.isBlank()) {
            Path p = Path.of(dumpPath);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.write(p, bytes);
        }

        Map<String, String> entries = unzipUtf8(bytes);
        assertTrue(entries.containsKey("[Content_Types].xml"));
        assertTrue(entries.containsKey("_rels/.rels"));
        assertTrue(entries.containsKey("word/_rels/document.xml.rels"));
        assertTrue(entries.containsKey("word/styles.xml"));
        assertTrue(entries.containsKey("word/footer1.xml"));
        assertTrue(entries.containsKey("word/document.xml"));

        String styles = entries.get("word/styles.xml");
        assertTrue(styles.contains("楷体_GB2312"));
        assertTrue(styles.contains("Arial"));
        assertTrue(styles.contains("w:firstLineChars=\"200\""));

        String docXml = entries.get("word/document.xml");
        assertTrue(docXml.contains("一、尽职调查核查范围与执行摘要"));
        assertTrue(docXml.contains("二、核心风险与重点事项分析"));
        assertTrue(docXml.contains("三、审阅结果汇总表"));
        assertTrue(docXml.contains("四、附录：未读、部分读取及待核对清单"));
        assertTrue(docXml.contains("补充协议扫描件.pdf"), "Unreadable file must appear honestly in appendix");
        assertTrue(docXml.contains("<w:tblHeader/>"), "Tables must repeat headers across pages");
        assertTrue(docXml.contains("<w:cantSplit/>"), "Table rows must not split across pages");
        assertTrue(docXml.contains("w:sz=\"12\""), "Table borders must be 1.5pt solid grid");
        assertFalse(docXml.contains("**"), "Zero raw bold markdown symbols allowed");
        assertFalse(docXml.contains("## "), "Zero raw heading markdown symbols allowed");
        assertTrue(docXml.contains("</w:tbl><w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/>"),
                "Final table must be followed by compact 1pt paragraph before sectPr to prevent trailing blank page");

        String footer = entries.get("word/footer1.xml");
        assertTrue(footer.contains("PAGE"), "Footer must include standard PAGE number field");
    }

    @Test
    void buildsEnglishRedFlagScopeReportCleanly() throws Exception {
        TabularDdReportService service = new TabularDdReportService(null, null, null, null, null);
        byte[] bytes = service.buildReportBytes(
                richSnapshot(),
                new TabularDdReportService.ReportOptions("red_flags", "en-US", List.of(), "DD Reports", "", false),
                "Key red-flag findings require pre-closing consent.");

        Map<String, String> entries = unzipUtf8(bytes);
        String docXml = entries.get("word/document.xml");
        assertTrue(docXml.contains("1. Executive Summary and Review Scope"));
        assertTrue(docXml.contains("2. Red-Flag and Key Findings by Review Topic"));
        assertTrue(docXml.contains("4. Appendix: Unreadable, Partial, Pending, and Needs-Check Files"));
        assertTrue(docXml.contains("CJ-CG-2019-006"));
    }

    @Test
    void p0_5_p1_1_p1_7_neverLabelsUnreadOrUnflaggedAsNormalSurfacesRedFlagAt35And1999AndStripsInternalAppHints() throws Exception {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需要同意", "text", 0, ""),
                new TabularTableSnapshot.ColumnDef("q2", "知识产权风险", "核心专利风险", "text", 1, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = new java.util.ArrayList<>();
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        List<TabularTableSnapshot.UnreadableFile> unreadList = new java.util.ArrayList<>();

        // Row 1: Unread scanned PDF carrying raw internal desktop OCR/billing text in failureDetail
        rows.add(new TabularTableSnapshot.RowEntry(1L, "扫描营业执照.pdf", "证照/扫描营业执照.pdf", "证照", 0, false,
                "unreadable", 0, "no_text_layer", "无文字层扫描件，请打开 OCR 设置（另行计费）"));
        unreadList.add(new TabularTableSnapshot.UnreadableFile(1L, "扫描营业执照.pdf", "证照/扫描营业执照.pdf", "证照",
                "unreadable", "no_text_layer", "无文字层扫描件，请打开 OCR 设置（另行计费）"));

        // Row 2: Unflagged row whose body text explicitly states "交割红旗"
        rows.add(new TabularTableSnapshot.RowEntry(2L, "专利许可主协议.docx", "知产/专利许可主协议.docx", "知产", 1, false,
                "read", 100, "", "", List.of(2L, 9002L), "专利许可协议组", 0L));
        cells.put("2:q1", new TabularTableSnapshot.EffectiveCell(
                2L, "q1", "无限制", "无限制", "", "clause", "todo", false, false, false, false, false,
                "none", "", List.of(), List.of(), "", ""));
        cells.put("2:q2", new TabularTableSnapshot.EffectiveCell(
                2L, "q2", "构成交割红旗，许可方可单方终止", "构成交割红旗，许可方可单方终止",
                "补充协议二约定实际控制人变更即触发重大风险。", "clause", "todo", false, false, false, false, false,
                "none", "",
                List.of(new TabularTableSnapshot.QuoteRef("第八条 控制权变更视为实质性违约。", "docx", 4, "第八条", 1, 9002L, "专利许可补充协议二.docx")),
                List.of(), "", ""));

        // Rows 3..36: 34 amber/edited items BEFORE position #35
        for (int i = 3; i <= 36; i++) {
            long fid = i;
            String fn = String.format("合同-%04d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fn, fn, "", i - 1, false, "read", 100, "", ""));
            cells.put(fid + ":q1", new TabularTableSnapshot.EffectiveCell(
                    fid, "q1", "需通知", "需通知", "常规通知义务", "clause", "todo", false, false, false, false, false,
                    "amber", "需提前通知", List.of(), List.of(), "", ""));
            cells.put(fid + ":q2", new TabularTableSnapshot.EffectiveCell(
                    fid, "q2", "未约定", "未约定", "", "silent", "none", false, false, false, false, false,
                    "none", "", List.of(), List.of(), "", ""));
        }

        // Row 37 (finding position #35+): Red-flag cell past the old 30-cell cap!
        rows.add(new TabularTableSnapshot.RowEntry(37L, "第35位红旗合同.docx", "第35位红旗合同.docx", "", 36, false, "read", 100, "", ""));
        cells.put("37:q1", new TabularTableSnapshot.EffectiveCell(
                37L, "q1", "禁止控制权变更", "禁止控制权变更", "违反将自动解除", "clause", "confirmed", true, false, true, false, false,
                "red", "第35位高风险红旗", List.of(), List.of(), "", ""));
        cells.put("37:q2", new TabularTableSnapshot.EffectiveCell(
                37L, "q2", "未约定", "未约定", "", "silent", "none", false, false, false, false, false,
                "none", "", List.of(), List.of(), "", ""));

        // Row 1999: Tail red-flag contract!
        rows.add(new TabularTableSnapshot.RowEntry(1999L, "第1999行尾部红旗合同.docx", "第1999行尾部红旗合同.docx", "", 1998, false, "read", 100, "", ""));
        cells.put("1999:q1", new TabularTableSnapshot.EffectiveCell(
                1999L, "q1", "触发加速到期与巨额违约金", "触发加速到期与巨额违约金", "核心融资协议红旗", "clause", "edited", true, true, false, false, false,
                "red", "交割前必须豁免", List.of(), List.of(), "", ""));
        cells.put("1999:q2", new TabularTableSnapshot.EffectiveCell(
                1999L, "q2", "未约定", "未约定", "", "silent", "none", false, false, false, false, false,
                "none", "", List.of(), List.of(), "", ""));

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                rows.size(), rows.size() - 1, 0, 1, 0, 0, 0, rows.size() * 2,
                1, 1, 0, 2, 34, 0, 2, 34, unreadList);
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "审计回归尽调表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);

        TabularDdReportService service = new TabularDdReportService(null, null, null, null, null);
        byte[] bytes = service.buildReportBytes(
                snap,
                new TabularDdReportService.ReportOptions("all", "zh-CN", List.of(), "尽调报告", "", false),
                "");

        String dumpPath = System.getenv("TABULAR_DD_AUDIT_DUMP");
        if (dumpPath != null && !dumpPath.isBlank()) {
            Path p = Path.of(dumpPath);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.write(p, bytes);
        }

        Map<String, String> entries = unzipUtf8(bytes);
        String docXml = entries.get("word/document.xml");

        // P0-5: NEVER label unread/unflagged rows as "常规" or "Normal"
        assertFalse(docXml.contains(">常规<"), "Unread/unflagged rows must NEVER be labeled 常规");
        assertTrue(docXml.contains("未审阅"), "Unread scan must display 未审阅");
        assertTrue(docXml.contains("未评级") || docXml.contains("待复核（含风险表述）"), "Unflagged rows must be 未评级 or 待复核");
        assertTrue(docXml.contains("待复核（含风险表述）"), "Unflagged row with red-flag text must be elevated to 待复核");

        // P0-5: Red flags at position #35 AND row #1,999 MUST appear in Section 1 Executive Summary (before Section 2)
        int sec2Idx = docXml.indexOf("二、核心风险与重点事项分析");
        assertTrue(sec2Idx > 0);
        String execSummaryXml = docXml.substring(0, sec2Idx);
        assertTrue(execSummaryXml.contains("已人工复核"), "Executive summary must prominently disclose lawyer verification ratio");
        assertTrue(execSummaryXml.contains("第35位红旗合同.docx"), "Red flag past position #30 must appear in Executive Summary");
        assertTrue(execSummaryXml.contains("第1999行尾部红旗合同.docx"), "Red flag at row #1,999 must appear in Executive Summary");

        // P1-1: File group member filename preserved in quote attribution
        assertTrue(docXml.contains("《专利许可补充协议二.docx》"), "Word DD report must attribute File Group quote to member filename");

        // P1-7: Orphan table header prevention (<w:keepNext/> inside header cells) & zero internal app/OCR/billing hints
        assertTrue(docXml.contains("<w:tblHeader/><w:cantSplit/></w:trPr><w:tc>"));
        assertTrue(docXml.contains("<w:keepNext/>"), "Header cells and pre-table captions must carry keepNext to prevent orphan headers");
        assertFalse(docXml.contains("打开 OCR 设置"), "Reader-facing Word prose must NOT contain desktop OCR settings instructions");
        assertFalse(docXml.contains("在设置中开启"), "Reader-facing Word prose must NOT contain app settings hints");
        assertFalse(docXml.contains("另行计费"), "Reader-facing Word prose must NOT contain internal billing instructions");
    }

    @Test
    void p0_5_and_p1_7_round2_partialRowReviewStatusSanitizerPreservesLegalTermsAndNarrativeFactsCarryStatus() throws Exception {
        // P1-7 narrow sanitizer: MUST preserve legitimate legal/business words while still stripping desktop OCR prompts
        String legalEn = "The billing dispute creates material exposure. Please open OCR settings to scan images.";
        String cleanedEn = TabularDdReportService.sanitizeReaderCopy(legalEn, true);
        assertTrue(cleanedEn.contains("The billing dispute creates material exposure."),
                "Sanitizer must NOT delete substantive legal sentences containing 'billing': " + cleanedEn);
        assertFalse(cleanedEn.contains("open OCR settings"), "Sanitizer must strip OCR settings instruction");

        String legalZh = "账户余额不足及计费周期争议构成重大违约风险。请打开 OCR 设置或选择不含扫描件识别（另行计费）。";
        String cleanedZh = TabularDdReportService.sanitizeReaderCopy(legalZh, false);
        assertTrue(cleanedZh.contains("账户余额不足及计费周期争议构成重大违约风险"),
                "Sanitizer must NOT delete substantive Chinese legal sentences containing '余额'/'计费': " + cleanedZh);
        assertFalse(cleanedZh.contains("打开 OCR 设置"), "Sanitizer must strip Chinese OCR settings hint");

        // P0-5 partial review (1 of 2 topics verified) must NOT label row as fully "已复核" / "Reviewed"
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "text", 0, "",
                        List.of(), List.of(), 88L, "ph1", "并购尽调标准_2026.docx", "v2026.1"),
                new TabularTableSnapshot.ColumnDef("q2", "违约责任", "违约条款", "text", 1, "")
        );
        TabularTableSnapshot.RowEntry partialRow = new TabularTableSnapshot.RowEntry(
                10L, "部分复核合同.docx", "部分复核合同.docx", "", 0, false, "read", 100, "", "");
        TabularTableSnapshot.RowEntry fullRow = new TabularTableSnapshot.RowEntry(
                11L, "全部复核合同.docx", "全部复核合同.docx", "", 1, false, "read", 100, "", "");

        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        // Row 10: q1 confirmed, q2 unverified draft (1/2)
        cells.put("10:q1", new TabularTableSnapshot.EffectiveCell(10L, "q1", "需书面同意", "需书面同意", "红旗",
                "clause", "confirmed", true, false, false, true, false, false, false, false,
                "red", "交割障碍", List.of(), List.of(), "", ""));
        cells.put("10:q2", new TabularTableSnapshot.EffectiveCell(10L, "q2", "违约金 10%", "违约金 10%", "待核",
                "clause", "todo", false, false, false, false, false, false, false, false,
                "amber", "中风险", List.of(), List.of(), "", ""));
        // Row 11: both q1 and q2 confirmed (2/2)
        cells.put("11:q1", new TabularTableSnapshot.EffectiveCell(11L, "q1", "无限制", "无限制", "",
                "clause", "confirmed", true, false, false, true, false, false, false, false,
                "green", "", List.of(), List.of(), "", ""));
        cells.put("11:q2", new TabularTableSnapshot.EffectiveCell(11L, "q2", "标准条款", "标准条款", "",
                "clause", "confirmed", true, false, false, true, false, false, false, false,
                "green", "", List.of(), List.of(), "", ""));

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                2, 2, 0, 0, 0, 0, 0, 4, 3, 0, 0, 1, 1, 2, 1, 1, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl_p", "复核状态测试", 1L, "2026-12-20T00:00:00Z",
                cols, List.of(partialRow, fullRow), cells, Map.of(), Map.of(), cov);

        TabularDdReportService service = new TabularDdReportService(null, null, null, null, null);
        String facts = service.buildExecutiveSummaryFacts(snap, snap.activeRows());
        assertTrue(facts.contains("verification=LAWYER_CONFIRMED"), "Confirmed finding must carry LAWYER_CONFIRMED status");
        assertTrue(facts.contains("verification=AI_DRAFT_UNVERIFIED"), "Unverified finding must carry AI_DRAFT_UNVERIFIED status");
        assertFalse(facts.contains("lower-priority"), "Must never mislabel omitted items as lower-priority");

        TabularDdReportService.ReportOptions opts = new TabularDdReportService.ReportOptions(
                "all", "zh-CN", List.of(), "", "", false,
                "买方立场", "收购目标公司 100% 股权", "单笔金额 >= 人民币 500 万元", "2026-12-20");
        byte[] bytes = service.buildReportBytes(snap, opts, "");
        String xml = unzipUtf8(bytes).get("word/document.xml");
        assertTrue(xml.contains("部分复核（1/2）"), "1/2 verified row must display '部分复核（1/2）'");
        assertTrue(xml.contains("已全部复核"), "2/2 verified row must display '已全部复核'");
        assertTrue(xml.contains("并购尽调标准_2026.docx"), "Section 2 must display Playbook provenance");
        assertTrue(xml.contains("v2026.1"), "Section 2 must display Playbook version stamp");
        assertTrue(xml.contains("买方立场") && xml.contains("2026-12-20"), "Section 1 must render supplied engagement parameters");

        // P0-5 full-list synthesis >120 red flags: item #125 must reach executive digest AND hierarchical narrative input with engagement context
        List<TabularTableSnapshot.RowEntry> manyRows = new java.util.ArrayList<>(125);
        Map<String, TabularTableSnapshot.EffectiveCell> manyCells = new LinkedHashMap<>();
        for (int i = 1; i <= 125; i++) {
            long fid = 5000L + i;
            String fname = String.format("RED-%03d.docx", i);
            manyRows.add(new TabularTableSnapshot.RowEntry(fid, fname, fname, "", i - 1, false, "read", 100, "", ""));
            manyCells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1", "重大红旗条款 #" + i, "重大红旗条款 #" + i, "风险 #" + i,
                    "clause", "confirmed", true, false, false, true, false, false, false, false,
                    "red", "红旗 #" + i, List.of(), List.of(), "", ""));
        }
        TabularTableSnapshot.CoverageAudit manyCov = new TabularTableSnapshot.CoverageAudit(
                125, 125, 0, 0, 0, 0, 0, 125, 125, 0, 0, 125, 0, 0, 125, 0, List.of());
        TabularTableSnapshot manySnap = new TabularTableSnapshot("tabular-review", 1L, "tbl_125", "大红旗表", 1L, "2026-12-20T00:00:00Z",
                List.of(cols.get(0)), manyRows, manyCells, Map.of(), Map.of(), manyCov);
        byte[] manyBytes = service.buildReportBytes(manySnap, opts, "");
        String manyXml = unzipUtf8(manyBytes).get("word/document.xml");
        int sec2Pos = manyXml.indexOf("二、核心风险与重点事项分析");
        assertTrue(sec2Pos > 0);
        assertTrue(manyXml.substring(0, sec2Pos).contains("RED-125.docx"),
                "Executive digest must preserve item #125 past the 100/120 threshold");
        String allFacts = service.buildExecutiveSummaryFacts(manySnap, manySnap.activeRows(), opts);
        assertTrue(allFacts.contains("RED-125.docx"), "Executive summary facts must include item #125");
        assertTrue(allFacts.contains("买方立场"), "Executive summary facts must carry engagement context");
    }

    @Test
    void sanitizeReaderCopyStripsLeakedEnumsAndLiteralAmberInExecutiveNarrative() {
        String zhRaw = "目前已完成人工复核并确认（LAWYER_CONFIRMED）的项目为零项，经律师编辑（LAWYER_EDITED）的项目为一项。"
                + "其余全部红旗及琥珀项（含琥珀旗与琥珀色风险）均为初筛未复核草稿（AI_DRAFT_UNVERIFIED），亦未发现已过期（STALE_UNVERIFIED或CONFIRMATION_INVALIDATED）项目。"
                + "个别 AI_DRAFT_UNVERIFIED 结论、RED_FLAG、AMBER_FLAG、GREEN_FLAG、NEEDS_CHECK 及 needs_review_risk_language 条目待核验。";
        String zhClean = TabularDdReportService.sanitizeReaderCopy(zhRaw, false);
        assertEquals(
                "目前已完成人工复核并确认的项目为零项，经律师编辑的项目为一项。"
                        + "其余全部红旗及黄旗项（含黄旗与中风险黄旗）均为初筛未复核草稿，亦未发现已过期（已过期待重跑或待重新确认）项目。"
                        + "个别初筛未复核草稿结论、高风险红旗、中风险黄旗、低风险绿旗、需核对及含风险表述待复核项条目待核验。",
                zhClean);

        String enRaw = "One item is lawyer-edited (LAWYER_EDITED), eight red flags (RED_FLAG) remain AI_DRAFT_UNVERIFIED (STALE_UNVERIFIED OR CONFIRMATION_INVALIDATED). "
                + "Another item is NEEDS_CHECK (needs_review_risk_language), plus one AMBER_FLAG and GREEN_FLAG.";
        String enClean = TabularDdReportService.sanitizeReaderCopy(enRaw, true);
        assertEquals(
                "One item is lawyer-edited, eight red flags remain preliminary AI draft (stale and pending re-verification or pending re-confirmation). "
                        + "Another item is needs review (unrated risk-language item), plus one amber flag and low risk.",
                enClean);

        // Standalone parenthetical verification qualifiers must NEVER be silently dropped,
        // even when an unrelated keyword ("draft"), prior sentence, or negation ("未过期") appears nearby
        assertEquals(
                "The licence is valid (preliminary AI draft).",
                TabularDdReportService.sanitizeReaderCopy("The licence is valid (AI_DRAFT_UNVERIFIED).", true));
        assertEquals(
                "The draft licence is valid (preliminary AI draft).",
                TabularDdReportService.sanitizeReaderCopy("The draft licence is valid (AI_DRAFT_UNVERIFIED).", true));
        assertEquals(
                "The licence is valid (pending re-confirmation).",
                TabularDdReportService.sanitizeReaderCopy("The licence is valid (CONFIRMATION_INVALIDATED).", true));
        assertEquals(
                "该证照有效（初筛未复核草稿）。",
                TabularDdReportService.sanitizeReaderCopy("该证照有效（AI_DRAFT_UNVERIFIED）。", false));
        assertEquals(
                "甲项为草稿。乙项证照有效（初筛未复核草稿）。",
                TabularDdReportService.sanitizeReaderCopy("甲项为草稿。乙项证照有效（AI_DRAFT_UNVERIFIED）。", false));
        assertEquals(
                "该证照未过期（待重新确认）。",
                TabularDdReportService.sanitizeReaderCopy("该证照未过期（CONFIRMATION_INVALIDATED）。", false));

        // Long horizontal whitespace runs must normalize in linear time (no quadratic backtracking)
        String longSpaces = "A" + " ".repeat(50_000) + "B" + " ".repeat(10_000) + ".";
        long t0 = System.nanoTime();
        String norm = TabularDdReportService.sanitizeReaderCopy(longSpaces, true);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals("A B.", norm);
        assertTrue(elapsedMs < 500, "Whitespace normalization should be linear time, took " + elapsedMs + "ms");
    }

    private static Map<String, String> unzipUtf8(byte[] bytes) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                out.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void theReportIsMarkedOnlyWhenTheAiWroteItsSummary(@org.junit.jupiter.api.io.TempDir Path home) { // dev-board#3049
        var reader = org.mockito.Mockito.mock(TabularTableReaderService.class);
        var files = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        var factory = org.mockito.Mockito.mock(com.checkba.service.ai.ChatModelFactory.class);
        var model = org.mockito.Mockito.mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        org.mockito.Mockito.when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(richSnapshot());
        org.mockito.Mockito.when(factory.getAuxChatModel()).thenReturn(model);
        org.mockito.Mockito.when(model.generate(org.mockito.ArgumentMatchers.<List<dev.langchain4j.data.message.ChatMessage>>any()))
                .thenReturn(dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("本次核查发现一项高风险条款。")));
        var folder = new com.checkba.model.entity.ProjectFile();
        folder.setId(5L); folder.setName("尽调报告"); folder.setIsFolder(true);
        org.mockito.Mockito.when(files.createFolder(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(folder);
        var saved = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        org.mockito.Mockito.when(files.createFileWithContent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("docx"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            saved.set(call.getArgument(6));
            var f = new com.checkba.model.entity.ProjectFile(); f.setId(6L); f.setName("r.docx"); return f;
        });
        var service = new TabularDdReportService(reader, files, org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class), factory, null);
        service.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, true));

        service.generateAndSave("tabular-review", 1L, 7L, "tbl1", new TabularDdReportService.ReportOptions("all", "zh-CN", List.of(), "尽调报告", "", true));
        assertEquals(7L, com.checkba.service.aigc.AigcTestLabels.entryOf(saved.get(), "docx", home, "review-table-report").userId());
        service.generateAndSave("tabular-review", 1L, 7L, "tbl1", new TabularDdReportService.ReportOptions("all", "zh-CN", List.of(), "尽调报告", "", false));
        assertNull(com.checkba.service.aigc.AigcTestLabels.record(saved.get(), "docx"));
    }
}
