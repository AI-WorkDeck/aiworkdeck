// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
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
        String md = VaultDocumentConverter.docxToMarkdown(new ByteArrayInputStream(out.toByteArray()));
        assertTrue(md.startsWith("## 第二条 交付\n"), md);
        assertTrue(md.contains("应于 **2026 年 3 月** 前交付。"), md);
        assertTrue(md.contains("| 项目 | 金额 |\n| --- | --- |\n| 货款\\|尾款 | 800 |"), md);
    }
}
