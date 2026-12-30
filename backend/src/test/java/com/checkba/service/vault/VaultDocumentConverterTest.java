// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.ai.tools.TrackedDocx;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class VaultDocumentConverterTest {

    @Test
    void docxBecomesMarkdownWithHeadingsBoldAndTables() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph h = doc.createParagraph();
            h.getCTP().addNewPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ONE);
            h.createRun().setText("第二条 交付");
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText("应于 ");
            for (String part : new String[]{"2026", " 年 ", "3", " 月"}) {
                XWPFRun r = p.createRun();
                r.setBold(true);
                r.setText(part);
            }
            p.createRun().setText(" 前交付。");
            XWPFTable t = doc.createTable(2, 2);
            t.getRow(0).getCell(0).setText("项目");
            t.getRow(0).getCell(1).setText("金额");
            t.getRow(1).getCell(0).setText("货款|尾款");
            t.getRow(1).getCell(1).setText("800");
            doc.write(out);
        }
        String md = VaultDocumentConverter.docxToMarkdown(out.toByteArray());
        assertTrue(md.startsWith("## 第二条 交付\n"), md);
        assertTrue(md.contains("应于 **2026 年 3 月** 前交付。"), md);
        assertTrue(md.contains("| 项目 | 金额 |\n| --- | --- |\n| 货款\\|尾款 | 800 |"), md);
    }

    /** dev-board#3140: the note taken from such a file runs deleted and inserted words together, so it has to say so. */
    @Test
    void noteSaysWhenTheChangesCouldNotBeMarked() throws Exception {
        byte[] docx = TrackedDocx.of(TrackedDocx.p("", TrackedDocx.run("验收期限 ") + TrackedDocx.del("7") + TrackedDocx.ins("15") + TrackedDocx.run(" 日")));
        assertFalse(VaultDocumentConverter.docxToMarkdown(docx).contains("没能标出来"));
        String md = VaultDocumentConverter.docxToMarkdown(TrackedDocx.withOversizedPart(docx));
        assertTrue(md.startsWith("> 这份文件的修订没能标出来"), md);
        assertTrue(md.contains("验收期限"), md);
    }

    @Test
    void trackedChangesUseAcceptedTextAndMarkdownSpecialsAreEscaped() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText("验收期限 ");
            var del = p.getCTP().addNewDel();
            del.setId(java.math.BigInteger.ONE);
            del.setAuthor("A");
            del.addNewR().addNewDelText().setStringValue("7");
            var ins = p.getCTP().addNewIns();
            ins.setId(java.math.BigInteger.TWO);
            ins.setAuthor("A");
            ins.addNewR().addNewT().setStringValue("15");
            p.getCTP().addNewR().addNewT().setStringValue(" 日");
            doc.createParagraph().createRun().setText("# 不是标题，见 [[附件]] 与 *注*");
            doc.createParagraph().createRun().setText("1. 不是列表");
            doc.createParagraph().createRun().setText("---");
            doc.createParagraph().createRun().setText("费用 #待定 见附件");
            doc.write(out);
        }
        String md = VaultDocumentConverter.docxToMarkdown(out.toByteArray());
        assertTrue(md.contains("验收期限 15 日"), md);
        assertFalse(md.contains("715"), md);
        assertTrue(md.contains("\\# 不是标题，见 \\[\\[附件\\]\\] 与 \\*注\\*"), md);
        assertTrue(md.contains("1\\. 不是列表"), md);
        assertTrue(md.contains("\n\\---\n"), md);          // 不变成分隔线
        assertTrue(md.contains("费用 \\#待定 见附件"), md); // 不变成 Obsidian 标签
    }

    @Test
    void localFilesConvertByPathWithoutTouchingThem(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        VaultDocumentConverter c = new VaultDocumentConverter(null, new com.checkba.service.DocumentTextService(null), null);
        java.nio.file.Path gbk = tmp.resolve("会议纪要.txt");
        java.nio.file.Files.write(gbk, "会议纪要：付款延期".getBytes(java.nio.charset.Charset.forName("GBK")));
        assertEquals("会议纪要：付款延期", c.toMarkdown(gbk).trim());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph p = doc.createParagraph();
            p.getCTP().addNewPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ZERO);
            p.createRun().setText("法律意见书");
            doc.createParagraph().createRun().setText("正文");
            doc.write(out);
        }
        java.nio.file.Path docx = tmp.resolve("意见书.docx");
        java.nio.file.Files.write(docx, out.toByteArray());
        long mtime = java.nio.file.Files.getLastModifiedTime(docx).toMillis();
        assertEquals("# 法律意见书\n\n正文\n", c.toMarkdown(docx));
        assertEquals(mtime, java.nio.file.Files.getLastModifiedTime(docx).toMillis());

        java.nio.file.Path kit = tmp.resolve("x.awd-recovery");
        java.nio.file.Files.writeString(kit, "secret");
        assertThrows(java.io.IOException.class, () -> c.toMarkdown(kit));
    }

    @Test
    void aFileKeptFromTheAiIsNotCopiedIntoTheKnowledgeBase() {
        var storage = org.mockito.Mockito.mock(com.checkba.storage.StorageServiceFactory.class);
        var c = new VaultDocumentConverter(storage, new com.checkba.service.DocumentTextService(storage), null);
        for (String name : java.util.List.of("a.pdf", "a.docx", "a.txt")) {
            var original = new com.checkba.model.entity.ProjectFile();
            original.setName(name);
            original.setFilePath("projects/1/" + name);
            original.setAiBlocked(true);
            var refused = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> c.toMarkdown(original));
            assertEquals(com.checkba.service.ProjectFileAccessService.aiBlockedNotice(), refused.getMessage());
        }
        org.mockito.Mockito.verifyNoInteractions(storage);
    }
}
