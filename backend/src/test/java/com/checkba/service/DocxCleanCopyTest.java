// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2460：「导出对外稿」的清洁稿 = 接受全部修订、去掉全部批注，源字节不动。 */
class DocxCleanCopyTest {

    private static String doc(byte[] docx) throws Exception {
        return DocxFinalViewTest.entries(docx).get("word/document.xml");
    }

    private static String text(byte[] docx) throws Exception {
        try (var d = new XWPFDocument(new ByteArrayInputStream(docx))) {
            StringBuilder sb = new StringBuilder();
            d.getParagraphs().forEach(p -> sb.append(p.getText()).append('\n'));
            d.getTables().forEach(t -> t.getRows().forEach(r -> sb.append(r.getCell(0).getText()).append('\n')));
            return sb.toString();
        }
    }

    @Test void insertionsAndDeletionsAreAcceptedAndTrackingIsTurnedOff() throws Exception {
        byte[] src = DocxFinalViewTest.trackedDocx("");
        byte[] before = src.clone();
        var r = DocxCleanCopy.apply(src);
        assertArrayEquals(before, src, "source bytes untouched");
        assertEquals(2, r.revisions());
        String xml = doc(r.bytes());
        assertFalse(xml.contains("DELETEDWORD"), xml);
        assertFalse(xml.matches("(?s).*<w:(ins|del)[\\s>].*"), xml);
        assertEquals("Keep this. INSERTEDWORD\n", text(r.bytes()));
        assertFalse(DocxFinalViewTest.entries(r.bytes()).get("word/settings.xml").contains("trackRevisions"));
    }

    @Test void commentsAreRemovedButTheCommentedTextStays() throws Exception {
        String body = "<w:p><w:commentRangeStart w:id=\"0\"/><w:r><w:t>第六条 违约金伍拾万元</w:t></w:r><w:commentRangeEnd w:id=\"0\"/>"
                + "<w:r><w:rPr><w:rStyle w:val=\"CommentReference\"/></w:rPr><w:commentReference w:id=\"0\"/></w:r></w:p>";
        byte[] src = withComments(DocxFinalViewTest.docx(body, ""),
                "<w:comments " + DocxFinalViewTest.W + "><w:comment w:id=\"0\" w:author=\"AI\"><w:p><w:r><w:t>理由：与损失相当</w:t></w:r></w:p></w:comment>"
                        + "<w:comment w:id=\"1\" w:author=\"AI\"><w:p><w:r><w:t>第二条</w:t></w:r></w:p></w:comment></w:comments>");
        var r = DocxCleanCopy.apply(src);
        assertEquals(2, r.comments());
        Map<String, String> out = DocxFinalViewTest.entries(r.bytes());
        assertFalse(out.get("word/comments.xml").contains("w:comment "), out.get("word/comments.xml"));
        assertFalse(out.get("word/comments.xml").contains("理由"));
        assertFalse(out.get("word/document.xml").matches("(?s).*comment(RangeStart|RangeEnd|Reference).*"));
        assertEquals("第六条 违约金伍拾万元\n", text(r.bytes()));
    }

    @Test void deletedParagraphsRowsAndFormattingChangesAreAccepted() throws Exception {
        String body = "<w:p><w:r><w:t>保留</w:t></w:r></w:p>"
                + "<w:p><w:pPr><w:rPr><w:del w:id=\"3\" w:author=\"A\"/></w:rPr></w:pPr><w:del w:id=\"4\" w:author=\"A\"><w:r><w:delText>整段删除</w:delText></w:r></w:del></w:p>"
                + "<w:p><w:r><w:rPr><w:b/><w:rPrChange w:id=\"5\" w:author=\"A\"><w:rPr/></w:rPrChange></w:rPr><w:t>加粗</w:t></w:r></w:p>"
                + "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>行一</w:t></w:r></w:p></w:tc></w:tr>"
                + "<w:tr><w:trPr><w:del w:id=\"6\" w:author=\"A\"/></w:trPr><w:tc><w:p><w:r><w:t>删掉的行</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
                + "<w:p/>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(body, ""));
        String xml = doc(r.bytes());
        assertFalse(xml.contains("整段删除") || xml.contains("删掉的行") || xml.contains("rPrChange"), xml);
        assertTrue(xml.contains("<w:b/>"), "accepted formatting stays");
        assertEquals("保留\n加粗\n\n行一\n", text(r.bytes()), "an ordinary empty paragraph is kept");
    }

    // ---- 被修订删除的单元格 / 列（w:cellDel） ----

    private static String cell(String text, String tcPr) {
        return "<w:tc>" + (tcPr.isEmpty() ? "" : "<w:tcPr>" + tcPr + "</w:tcPr>") + "<w:p><w:r><w:t>" + text + "</w:t></w:r></w:p></w:tc>";
    }

    private static final String CELL_DEL = "<w:cellDel w:id=\"9\" w:author=\"A\" w:date=\"2026-12-01T10:00:00Z\"/>";

    /** cols 个网格列、每列 2000 twips、固定表宽；rows 为各行拼好的单元格。 */
    private static String table(int cols, String... rows) {
        StringBuilder sb = new StringBuilder("<w:tbl><w:tblPr><w:tblW w:w=\"" + (2000 * cols) + "\" w:type=\"dxa\"/></w:tblPr><w:tblGrid>");
        for (int i = 0; i < cols; i++) sb.append("<w:gridCol w:w=\"2000\"/>");
        sb.append("</w:tblGrid>");
        for (String r : rows) sb.append("<w:tr>").append(r).append("</w:tr>");
        return sb.append("</w:tbl><w:p/>").toString();
    }

    /** 第一张表逐行逐格的文字，形如 [R1C1, R1C2][R2C1, R2C2]。 */
    private static String cells(byte[] docx) throws Exception {
        try (var d = new XWPFDocument(new ByteArrayInputStream(docx))) {
            StringBuilder sb = new StringBuilder();
            for (var row : d.getTables().get(0).getRows()) {
                sb.append('[');
                for (int i = 0; i < row.getTableCells().size(); i++) sb.append(i == 0 ? "" : ", ").append(row.getCell(i).getText());
                sb.append(']');
            }
            return sb.toString();
        }
    }

    private static int count(String xml, String tag) {
        return xml.split("<w:" + tag + "[\\s/>]", -1).length - 1;
    }

    @Test void aDeletedLastColumnIsRemovedWithItsGridColumn() throws Exception {
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("R1C1", "") + cell("R1C2", CELL_DEL), cell("R2C1", "") + cell("R2C2", CELL_DEL)), ""));
        assertEquals("[R1C1][R2C1]", cells(r.bytes()));
        String xml = doc(r.bytes());
        assertFalse(xml.contains("R1C2") || xml.contains("R2C2") || xml.contains("cellDel"), xml);
        assertEquals(1, count(xml, "gridCol"), xml);
        assertTrue(xml.contains("<w:tblW w:type=\"dxa\" w:w=\"2000\"/>") || xml.contains("<w:tblW w:w=\"2000\" w:type=\"dxa\"/>"), xml);
        assertEquals(2, r.revisions());
    }

    @Test void aDeletedMiddleColumnIsRemoved() throws Exception {
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(3,
                cell("R1C1", "") + cell("R1C2", CELL_DEL) + cell("R1C3", ""),
                cell("R2C1", "") + cell("R2C2", CELL_DEL) + cell("R2C3", "")), ""));
        assertEquals("[R1C1, R1C3][R2C1, R2C3]", cells(r.bytes()));
        assertEquals(2, count(doc(r.bytes()), "gridCol"));
    }

    @Test void aDeletedCellWhoseTextIsAlsoTrackedAsDeletedLeavesNoEmptyColumn() throws Exception {
        String delCell = "<w:tc><w:tcPr>" + CELL_DEL + "</w:tcPr><w:p><w:del w:id=\"7\" w:author=\"A\"><w:r><w:delText>%s</w:delText></w:r></w:del></w:p></w:tc>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("R1C1", "") + delCell.formatted("R1C2"), cell("R2C1", "") + delCell.formatted("R2C2")), ""));
        assertEquals("[R1C1][R2C1]", cells(r.bytes()));
        assertEquals(1, count(doc(r.bytes()), "gridCol"));
    }

    @Test void deletedCellTextWithoutCellDelKeepsTheEmptyCell() throws Exception {
        // 只删了格里的字、没删格：Word 接受后格还在，只是空的
        String emptied = "<w:tc><w:p><w:del w:id=\"7\" w:author=\"A\"><w:r><w:delText>R1C2</w:delText></w:r></w:del></w:p></w:tc>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2, cell("R1C1", "") + emptied), ""));
        assertEquals("[R1C1, ]", cells(r.bytes()));
        assertEquals(2, count(doc(r.bytes()), "gridCol"));
    }

    @Test void controlADeletedRowIsStillRemovedAndColumnsStay() throws Exception {
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("R1C1", "") + cell("R1C2", ""),
                "<w:trPr><w:del w:id=\"6\" w:author=\"A\"/></w:trPr>" + cell("R2C1", "") + cell("R2C2", "")), ""));
        assertEquals("[R1C1, R1C2]", cells(r.bytes()));
        assertEquals(2, count(doc(r.bytes()), "gridCol"));
        assertEquals(1, r.revisions());
    }

    @Test void controlAnInsertedColumnIsKept() throws Exception {
        String ins = "<w:cellIns w:id=\"8\" w:author=\"A\"/>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("R1C1", "") + cell("R1C2", ins), cell("R2C1", "") + cell("R2C2", ins)), ""));
        assertEquals("[R1C1, R1C2][R2C1, R2C2]", cells(r.bytes()));
        String xml = doc(r.bytes());
        assertEquals(2, count(xml, "gridCol"));
        assertFalse(xml.contains("cellIns"), xml);
    }

    // ---- 单元格纵向合并修订（w:cellMerge，ECMA-376 17.13.5.3 的例子） ----

    @Test void aTrackedVerticalMergeIsAppliedAndTheHiddenTextMovesToTheTopCell() throws Exception {
        String merged = "<w:tc><w:tcPr><w:tcW w:w=\"2000\" w:type=\"dxa\"/><w:vAlign w:val=\"top\"/><w:cellMerge w:id=\"0\" w:author=\"A\" w:vMerge=\"cont\"/></w:tcPr>"
                + "<w:p><w:r><w:t>Four</w:t></w:r></w:p></w:tc>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("One", "") + cell("Two", ""), cell("Three", "") + merged), ""));
        String xml = doc(r.bytes());
        assertFalse(xml.contains("cellMerge"), xml);
        assertEquals(1, r.revisions());
        // 首格成为合并起点，续接格成为 <w:vMerge/>，排在 vAlign 前（CT_TcPr 顺序）
        assertTrue(xml.contains("<w:vMerge w:val=\"restart\"/>"), xml);
        assertTrue(xml.contains("<w:vMerge/><w:vAlign"), xml);
        // 续接格的内容 Word 不显示：挪进首格，不留看不见的文字
        assertEquals("[One, TwoFour][Three, ]", cells(r.bytes()));
        assertTrue(xml.contains("<w:t>Two</w:t></w:r></w:p><w:p><w:r><w:t>Four</w:t>"), "moved as its own paragraph: " + xml);
    }

    @Test void aTrackedVerticalSplitRemovesTheMerge() throws Exception {
        String split = "<w:tc><w:tcPr><w:vMerge/><w:cellMerge w:id=\"0\" w:author=\"A\" w:vMergeOrig=\"cont\"/></w:tcPr>"
                + "<w:p><w:r><w:t>Four</w:t></w:r></w:p></w:tc>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2,
                cell("One", "") + cell("Two", "<w:vMerge w:val=\"restart\"/>"), cell("Three", "") + split), ""));
        String xml = doc(r.bytes());
        assertFalse(xml.contains("cellMerge") || xml.contains("<w:vMerge/>"), xml);
        assertEquals("[One, Two][Three, Four]", cells(r.bytes()));
    }

    // ---- 被删的段落标记（GitHub #2388） ----

    private static final String MARK_DEL = "<w:pPr><w:rPr><w:del w:id=\"1\" w:author=\"A\" w:date=\"2026-12-01T10:00:00Z\"/></w:rPr></w:pPr>";

    private static String paragraphs(byte[] docx) throws Exception {
        try (var d = new XWPFDocument(new ByteArrayInputStream(docx))) {
            StringBuilder sb = new StringBuilder();
            d.getParagraphs().forEach(p -> sb.append('[').append(p.getText()).append(']'));
            return sb.toString();
        }
    }

    @Test void aDeletedParagraphMarkMergesTheParagraphWithTheNextOne() throws Exception {
        String body = "<w:p>" + MARK_DEL + "<w:r><w:t>请在收到样品后</w:t></w:r></w:p>"
                + "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:rPr><w:b/></w:rPr><w:t>三天内回复。</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>附件另送。</w:t></w:r></w:p>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(body, ""));
        assertEquals("[请在收到样品后三天内回复。][附件另送。]", paragraphs(r.bytes()));
        assertEquals(1, r.revisions());
        String xml = doc(r.bytes());
        assertFalse(xml.contains("w:del"), xml);
        assertTrue(xml.contains("<w:jc w:val=\"center\"/>"), "the surviving paragraph mark keeps its properties");
        assertTrue(xml.contains("<w:b/>"), "run formatting kept");
    }

    @Test void consecutiveDeletedParagraphMarksMergeIntoOneParagraph() throws Exception {
        String body = "<w:p>" + MARK_DEL + "<w:r><w:t>请在收到样品后</w:t></w:r></w:p>"
                + "<w:p>" + MARK_DEL + "<w:r><w:t>三天内回复。</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>附件另送。</w:t></w:r></w:p>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(body, ""));
        assertEquals("[请在收到样品后三天内回复。附件另送。]", paragraphs(r.bytes()));
        assertEquals(2, r.revisions());
    }

    @Test void anEmptyParagraphWithADeletedMarkDisappears() throws Exception {
        String body = "<w:p><w:r><w:t>甲</w:t></w:r></w:p><w:p>" + MARK_DEL + "</w:p><w:p><w:r><w:t>乙</w:t></w:r></w:p>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(body, ""));
        assertEquals("[甲][乙]", paragraphs(r.bytes()));
    }

    @Test void aDeletedMarkOnTheLastParagraphOfACellDoesNotEmptyTheCell() throws Exception {
        String cellWithMark = "<w:tc><w:p>" + MARK_DEL + "</w:p></w:tc>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(table(2, cell("R1C1", "") + cellWithMark), ""));
        assertEquals("[R1C1, ]", cells(r.bytes()));
        String xml = doc(r.bytes());
        assertEquals(3, count(xml, "p"), "each cell keeps a paragraph, plus the body paragraph: " + xml);
    }

    @Test void ordinaryParagraphsAreUntouched() throws Exception {
        String body = "<w:p><w:r><w:t>一</w:t></w:r></w:p><w:p><w:r><w:t>二</w:t></w:r></w:p><w:p/><w:p><w:r><w:t>三</w:t></w:r></w:p>";
        var r = DocxCleanCopy.apply(DocxFinalViewTest.docx(body, ""));
        assertEquals("[一][二][][三]", paragraphs(r.bytes()));
        assertEquals(0, r.revisions());
    }

    @Test void aFileThatIsNotWordIsRefused() {
        assertThrows(IOException.class, () -> DocxCleanCopy.apply("not a zip".getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] withComments(byte[] docx, String commentsXml) throws Exception {
        var buf = new ByteArrayOutputStream();
        try (var in = new ZipInputStream(new ByteArrayInputStream(docx)); var out = new ZipOutputStream(buf)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                out.putNextEntry(new ZipEntry(e.getName()));
                out.write(in.readAllBytes());
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry("word/comments.xml"));
            out.write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + commentsXml).getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return buf.toByteArray();
    }
}
