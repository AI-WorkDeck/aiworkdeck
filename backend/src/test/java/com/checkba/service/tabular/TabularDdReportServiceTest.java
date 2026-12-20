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
}
