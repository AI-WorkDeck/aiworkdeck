// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util.style;

import com.checkba.service.ai.AiDocxExportService;
import com.checkba.util.DocxStyleHelper;
import com.vladsch.flexmark.docx.converter.DocxRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.docx4j.XmlUtils;
import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import org.docx4j.wml.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.xml.bind.JAXBElement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AI 生成文档的表格与分页（dev-board#2516）：列宽按内容、行不跨页、序号不靠右、标题与下文同页。
 */
class GeneratedTableLayoutTest {

    static final String RISK_TABLE = """
            ## 风险清单

            | 序号 | 风险事项 | 风险等级 | 来源 | 说明 |
            |---|---|---|---|---|
            | 1 | 原告违约事实抗辩 | 高 | 答辩状第二条 | 被告主张原告未在 10 个工作日内修复 2 号设备，若被告能提供 2025 年 9 月 18 日、10 月 9 日的电子邮件及合同第七条约定，则原告可能被认定违约在先。需核实合同第七条维修义务条款及往来邮件。 |
            | 2 | 先履行抗辩权成立风险 | 高 | 答辩状第三条 | 若原告违约在先的事实成立，被告暂停支付租金的行为可能被法院认定为合法行使先履行抗辩权。 |
            | 3 | 违约金调减 | 中 | 答辩状第四条 | 被告请求调减日万分之五的违约金。 |
            """;

    static WordprocessingMLPackage render(String md) throws Exception {
        MutableDataSet options = AiDocxExportService.markdownOptions();
        WordprocessingMLPackage pkg = WordprocessingMLPackage.createPackage();
        DocxStyleHelper.addMissingStyles(pkg);
        DocxRenderer.builder(options).build().render(Parser.builder(options).build().parse(md), pkg);
        DocxStyleHelper.applyStandardFormat(pkg);
        return pkg;
    }

    static Tbl firstTable(WordprocessingMLPackage pkg) {
        for (Object o : pkg.getMainDocumentPart().getContent()) {
            if (XmlUtils.unwrap(o) instanceof Tbl t) return t;
        }
        throw new AssertionError("no table");
    }

    static List<Tr> rows(Tbl t) {
        List<Tr> out = new ArrayList<>();
        for (Object o : t.getContent()) if (XmlUtils.unwrap(o) instanceof Tr tr) out.add(tr);
        return out;
    }

    static List<Tc> cells(Tr tr) {
        List<Tc> out = new ArrayList<>();
        for (Object o : tr.getContent()) if (XmlUtils.unwrap(o) instanceof Tc tc) out.add(tc);
        return out;
    }

    static boolean hasTrFlag(Tr tr, String name) {
        if (tr.getTrPr() == null) return false;
        for (JAXBElement<?> e : tr.getTrPr().getCnfStyleOrDivIdOrGridBefore()) {
            if (name.equals(e.getName().getLocalPart())) {
                Object v = e.getValue();
                return !(v instanceof BooleanDefaultTrue b) || b.isVal();
            }
        }
        return false;
    }

    static long textWidth(WordprocessingMLPackage pkg) {
        SectPr s = pkg.getMainDocumentPart().getJaxbElement().getBody().getSectPr();
        return s.getPgSz().getW().longValue() - s.getPgMar().getLeft().longValue() - s.getPgMar().getRight().longValue();
    }

    // ------------------------------------------------------------------ 纯函数

    @Test
    @DisplayName("列宽按内容：序号、风险等级窄，说明最宽，总宽等于可用宽")
    void contentWidthsFavourProse() {
        List<List<String>> rows = List.of(
                List.of("序号", "风险事项", "风险等级", "来源", "说明"),
                List.of("1", "原告违约事实抗辩", "高", "答辩状第二条",
                        "被告主张原告未在 10 个工作日内修复 2 号设备，若被告能提供电子邮件及合同第七条约定，则原告可能被认定违约在先。"),
                List.of("2", "先履行抗辩权成立风险", "高", "答辩状第三条", "若原告违约在先的事实成立，被告暂停支付租金的行为可能被认定为合法。"));
        List<Long> w = TableLayout.contentWidths(rows, 1, 10, 8900, 160);
        assertEquals(5, w.size());
        assertEquals(8900, w.stream().mapToLong(Long::longValue).sum());
        long serial = w.get(0), level = w.get(2), prose = w.get(4);
        assertTrue(serial < 8900 * 0.12, "序号列应窄: " + w);
        assertTrue(level < 8900 * 0.15, "风险等级列应窄: " + w);
        for (int i = 0; i < 4; i++) assertTrue(prose > w.get(i), "说明列应最宽: " + w);
        // 短列不折行：风险事项最长 10 个字，整句放得下
        assertTrue(w.get(1) >= TableLayout.ems("先履行抗辩权成立风险") * 200 + 160, w.toString());
    }

    @Test
    @DisplayName("两列长文：大体平分")
    void twoProseColumnsShare() {
        String a = "无法判断被告是否满足十个工作日未修复的违约前提条件，需要调取原文核实";
        List<List<String>> rows = List.of(List.of("缺口", "影响"), List.of(a, a));
        List<Long> w = TableLayout.contentWidths(rows, 1, 10, 9000, 160);
        assertEquals(9000, w.get(0) + w.get(1));
        assertTrue(Math.abs(w.get(0) - w.get(1)) < 900, w.toString());
    }

    @Test
    @DisplayName("内容都很短时铺满版心，按内容比例")
    void allShortColumnsFill() {
        List<List<String>> rows = List.of(List.of("项目", "金额"), List.of("租金", "160,000"));
        List<Long> w = TableLayout.contentWidths(rows, 1, 10, 9000, 160);
        assertEquals(9000, w.get(0) + w.get(1));
    }

    // ------------------------------------------------------------------ 整条导出链

    @Test
    @DisplayName("house 画像下表格有按内容的 tblGrid + 固定布局，总宽不超出版心")
    void exportedTableGetsContentGrid() throws Exception {
        WordprocessingMLPackage pkg = render(RISK_TABLE);
        Tbl t = firstTable(pkg);
        assertNotNull(t.getTblGrid(), "应写 tblGrid");
        List<TblGridCol> cols = t.getTblGrid().getGridCol();
        assertEquals(5, cols.size());
        long sum = cols.stream().mapToLong(c -> c.getW().longValue()).sum();
        long ind = t.getTblPr().getTblInd() == null ? 0 : t.getTblPr().getTblInd().getW().longValue();
        assertEquals(textWidth(pkg) - ind, sum, "总宽 = 版心宽 − 表格缩进");
        assertTrue(cols.get(0).getW().longValue() * 4 < cols.get(4).getW().longValue(), "序号远窄于说明");
        assertEquals(STTblLayoutType.FIXED, t.getTblPr().getTblLayout().getType());
        // 每格 tcW 与网格一致
        for (Tr tr : rows(t)) {
            List<Tc> cs = cells(tr);
            for (int i = 0; i < cs.size(); i++) {
                assertEquals(cols.get(i).getW(), cs.get(i).getTcPr().getTcW().getW());
            }
        }
    }

    @Test
    @DisplayName("每行不跨页（cantSplit），表头跨页重复（tblHeader）")
    void rowsDoNotSplit() throws Exception {
        Tbl t = firstTable(render(RISK_TABLE));
        List<Tr> rs = rows(t);
        assertTrue(hasTrFlag(rs.get(0), "tblHeader"));
        for (Tr tr : rs) assertTrue(hasTrFlag(tr, "cantSplit"), "每行都应 cantSplit");
    }

    @Test
    @DisplayName("超过三分之一页高的行允许跨页，免得整行挪页留下大片空白")
    void veryTallRowMaySplit() throws Exception {
        String longText = "很长的说明文字。".repeat(400);
        Tbl t = firstTable(render("| 序号 | 说明 |\n|---|---|\n| 1 | 短 |\n| 2 | " + longText + " |\n"));
        List<Tr> rs = rows(t);
        assertTrue(hasTrFlag(rs.get(1), "cantSplit"));
        assertFalse(hasTrFlag(rs.get(2), "cantSplit"));
    }

    @Test
    @DisplayName("序号列居中，不被推到右边")
    void serialCellsCentered() throws Exception {
        Tbl t = firstTable(render(RISK_TABLE));
        Tc serial = cells(rows(t).get(1)).get(0);
        P p = (P) XmlUtils.unwrap(serial.getContent().get(0));
        assertEquals(JcEnumeration.CENTER, p.getPPr().getJc().getVal());
    }

    @Test
    @DisplayName("模板画像里有匹配列数的列宽样本时仍以样本为准")
    void profileSampleStillWins() throws Exception {
        StyleProfile profile = StyleProfiles.houseDefault().merge(StyleProfiles.parse("""
                {"schemaVersion":1,"table":{"columnWidths":{"mode":"twips","samples":[[1000,2000,1000,1000,4000]]}}}
                """));
        MutableDataSet options = AiDocxExportService.markdownOptions();
        WordprocessingMLPackage pkg = WordprocessingMLPackage.createPackage();
        DocxStyleHelper.addMissingStyles(pkg);
        DocxRenderer.builder(options).build().render(Parser.builder(options).build().parse(RISK_TABLE), pkg);
        DocxStyleHelper.applyProfile(pkg, profile);
        List<TblGridCol> cols = firstTable(pkg).getTblGrid().getGridCol();
        assertEquals(1000, cols.get(0).getW().longValue());
        assertEquals(4000, cols.get(4).getW().longValue());
    }

    @Test
    @DisplayName("各级标题与下文同页（keepNext），正文与列表段落不带 keepNext，避免连锁挪页")
    void headingsKeepWithNextBodyDoesNot() throws Exception {
        WordprocessingMLPackage pkg = render("# 标题\n\n## 二级\n\n###### 六级\n\n正文。\n\n- 列表一\n- 列表二\n");
        Styles styles = pkg.getMainDocumentPart().getStyleDefinitionsPart().getJaxbElement();
        for (Style s : styles.getStyle()) {
            String id = s.getStyleId();
            boolean keep = s.getPPr() != null && s.getPPr().getKeepNext() != null && s.getPPr().getKeepNext().isVal();
            if (id.matches("Heading[1-6]")) assertTrue(keep, id + " 应 keepNext");
            if (id.equals("Normal") || id.equals("BodyText") || id.equals("ParagraphTextBody")) assertFalse(keep, id + " 不应 keepNext");
        }
        for (Object o : pkg.getMainDocumentPart().getContent()) {
            if (XmlUtils.unwrap(o) instanceof P p && p.getPPr() != null && p.getPPr().getNumPr() != null) {
                assertTrue(p.getPPr().getKeepNext() == null || !p.getPPr().getKeepNext().isVal(), "列表段落不应 keepNext");
            }
        }
    }

    @Test
    @DisplayName("Markdown 的 --- 有样式定义：画成一条细线，不是一段没定义样式的空段落")
    void horizontalRuleHasStyle() throws Exception {
        WordprocessingMLPackage pkg = render("上文。\n\n---\n\n## 下一节\n");
        Style hr = null;
        for (Style s : pkg.getMainDocumentPart().getStyleDefinitionsPart().getJaxbElement().getStyle()) {
            if ("HorizontalLine".equals(s.getStyleId())) hr = s;
        }
        assertNotNull(hr, "应定义 HorizontalLine 样式");
        assertNotNull(hr.getPPr().getPBdr().getBottom(), "应有下边框");
        assertEquals(0, hr.getPPr().getInd().getFirstLine().intValue());
    }

    static boolean rowKeepsWithNext(Tr tr) {
        for (Tc tc : cells(tr)) {
            for (Object o : tc.getContent()) {
                if (XmlUtils.unwrap(o) instanceof P p) {
                    if (p.getPPr() == null || p.getPPr().getKeepNext() == null || !p.getPPr().getKeepNext().isVal()) return false;
                }
            }
        }
        return true;
    }

    @Test
    @DisplayName("不到半页的表整张不拆：除最后一行外每行段落 keepNext")
    void shortTableKeptTogether() throws Exception {
        List<Tr> rs = rows(firstTable(render(RISK_TABLE)));
        for (int i = 0; i < rs.size() - 1; i++) assertTrue(rowKeepsWithNext(rs.get(i)), "第 " + i + " 行应 keepNext");
        assertFalse(rowKeepsWithNext(rs.get(rs.size() - 1)), "最后一行不 keepNext，否则表连着后文");
    }

    @Test
    @DisplayName("超过半页的表照常可拆，但表头带前两行、最后两行在一起，不留单行")
    void longTableAvoidsLoneRows() throws Exception {
        StringBuilder md = new StringBuilder("| 序号 | 说明 |\n|---|---|\n");
        for (int i = 1; i <= 40; i++) {
            md.append("| ").append(i).append(" | 被告主张原告未在约定期限内修复设备，需核实往来邮件与维修记录，确认通知是否送达及其内容。 |\n");
        }
        List<Tr> rs = rows(firstTable(render(md.toString())));
        int n = rs.size();
        assertEquals(41, n);
        assertTrue(rowKeepsWithNext(rs.get(0)), "表头");
        assertTrue(rowKeepsWithNext(rs.get(1)), "第一行正文与第二行一起");
        assertFalse(rowKeepsWithNext(rs.get(2)), "中间行可以断开");
        assertFalse(rowKeepsWithNext(rs.get(n / 2)), "中间行可以断开");
        assertTrue(rowKeepsWithNext(rs.get(n - 2)), "倒数第二行带上最后一行");
        assertFalse(rowKeepsWithNext(rs.get(n - 1)));
    }
}
