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
