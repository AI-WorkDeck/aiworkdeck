// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** patrol 20261203-1750: the xlsx version comparison showed print header/footer codes as added content. */
class VersionFileTextTest {

    @Test
    void spreadsheetTextHasCellsAndSheetNamesButNoHeaderFooterCodes() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("费用明细");
            sheet.createRow(0).createCell(0).setCellValue("差旅费 1200");
            sheet.getHeader().setCenter("&\"Times New Roman,Regular\"&12&A");
            sheet.getFooter().setCenter("&\"Times New Roman,Regular\"&12Page &P");
            wb.write(out);
            bytes = out.toByteArray();
        }
        String text = VersionController.versionText(bytes, "财务/New workbook.xlsx");
        assertTrue(text.contains("费用明细"), text);
        assertTrue(text.contains("差旅费 1200"), text);
        assertFalse(text.contains("&A") || text.contains("&P") || text.contains("Times New Roman"), text);
    }

    @Test
    void wordHeadersStayInTheComparisonText() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("正文条款");
            XWPFHeader header = doc.createHeader(HeaderFooterType.DEFAULT);
            header.createParagraph().createRun().setText("保密文件");
            doc.write(out);
            bytes = out.toByteArray();
        }
        String text = VersionController.versionText(bytes, "合同.docx");
        assertTrue(text.contains("正文条款") && text.contains("保密文件"), text);
    }
}
