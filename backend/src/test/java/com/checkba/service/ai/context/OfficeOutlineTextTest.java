// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.context;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCell;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class OfficeOutlineTextTest {

    private static byte[] fixture(String name) throws Exception {
        return Files.readAllBytes(Path.of("..", "scripts", "eval", "fixtures", name));
    }

    @Test
    void xlsxOutlineCarriesRowNumbersColumnLettersAndReadableDates() throws Exception {
        String out = OfficeOutlineText.of("案件台账.xlsx", fixture("case-ledger.xlsx"));
        assertThat(out).contains("## 工作表 1「台账」 已用区域 A1:F9（9 行 × 6 列）");
        assertThat(out).contains("3: A=(2025)示0105民初1187号 | B=样例物流");
        assertThat(out).contains("E=2025-03-02");
        assertThat(out).contains("## 工作表 2「费用」");
    }

    @Test
    void pptxOutlineCarriesPageNumbersTitlesAndBullets() throws Exception {
        String out = OfficeOutlineText.of("案件汇报.pptx", fixture("case-report.pptx"));
        assertThat(out).contains("共 5 页");
        assertThat(out).contains("## 第 2 页：案件概况");
        assertThat(out).contains("- 原告：示范科技有限公司");
        assertThat(out).contains("## 第 5 页：风险提示");
    }

    /** A1=200, B1=80, C1 = A1-B1; {@code cache} shapes the saved result exactly as it sits in the file. */
    private static byte[] formulaCacheWorkbook(java.util.function.Consumer<CTCell> cache) throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            var row = workbook.createSheet("S").createRow(0);
            row.createCell(0).setCellValue(200);
            row.createCell(1).setCellValue(80);
            var cell = row.createCell(2);
            cell.setCellFormula("A1-B1");
            cache.accept(cell.getCTCell());
            var out = new java.io.ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static String outlineRow(java.util.function.Consumer<CTCell> cache) throws Exception {
        String out = OfficeOutlineText.xlsx(formulaCacheWorkbook(cache));
        return out.lines().filter(l -> l.startsWith("1: ")).findFirst().orElseThrow();
    }

    @Test
    void xlsxFormulaWithoutSavedResultIsUnknownNotZero() throws Exception {
        String unknown = "1: A=200 | B=80 | C==A1-B1 → " + OfficeOutlineText.NO_SAVED_RESULT;
        assertThat(outlineRow(ct -> { if (ct.isSetV()) ct.unsetV(); })).isEqualTo(unknown);
        assertThat(outlineRow(ct -> ct.setV(""))).isEqualTo(unknown);
        assertThat(outlineRow(ct -> { ct.setT(STCellType.E); if (ct.isSetV()) ct.unsetV(); })).isEqualTo(unknown);
        assertThat(OfficeOutlineText.xlsx(formulaCacheWorkbook(ct -> ct.setV(""))))
                .doesNotContain("120").contains("无保存结果");
    }

    @Test
    void xlsxSavedFormulaResultsKeepTheirValueAndAreNeverRecalculated() throws Exception {
        assertThat(outlineRow(ct -> ct.setV("0"))).isEqualTo("1: A=200 | B=80 | C==A1-B1 → 0");
        assertThat(outlineRow(ct -> ct.setV("120"))).isEqualTo("1: A=200 | B=80 | C==A1-B1 → 120");
        assertThat(outlineRow(ct -> ct.setV("999"))).isEqualTo("1: A=200 | B=80 | C==A1-B1 → 999");
        assertThat(outlineRow(ct -> { ct.setT(STCellType.STR); ct.setV("paid"); })).endsWith("C==A1-B1 → paid");
        assertThat(outlineRow(ct -> { ct.setT(STCellType.STR); ct.setV(""); })).endsWith("C==A1-B1");
        assertThat(outlineRow(ct -> { ct.setT(STCellType.B); ct.setV("1"); })).endsWith("C==A1-B1 → true");
        assertThat(outlineRow(ct -> { ct.setT(STCellType.E); ct.setV("#DIV/0!"); })).endsWith("C==A1-B1 → #DIV/0!");
    }
}
