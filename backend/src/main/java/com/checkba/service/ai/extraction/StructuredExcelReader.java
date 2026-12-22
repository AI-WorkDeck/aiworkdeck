// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipInputStream;

/** Bounded workbook inspection. Formula caches are displayed; untrusted formulas are never executed. */
public final class StructuredExcelReader {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_EXPANDED_BYTES = 16 * 1024 * 1024;
    static final int MAX_CELLS = 20_000;
    static final int MAX_TEXT = 2_000_000;
    static final int MAX_INPUT_CELLS = 100_000;
    /** Model-facing marker for a formula whose file has no saved result; ExtractionPrompts explains it. */
    static final String NO_SAVED_RESULT = "[no saved result, value unknown]";
    public record CellSpan(int start, int end, String address, String formula) {}
    public record Result(String text, List<CellSpan> cells, boolean fullyRead) {}

    private StructuredExcelReader() {}

    public static Result read(byte[] bytes) throws Exception {
        return read(bytes, MAX_CELLS);
    }

    static Result read(byte[] bytes, int cellLimit) throws Exception {
        if (bytes == null || bytes.length == 0) throw new IOException("empty workbook");
        if (bytes.length > MAX_BYTES) throw new EmailDocumentParser.LimitException();
        if (bytes[0] != 'P' && bytes.length > 2 * 1024 * 1024) throw new EmailDocumentParser.LimitException();
        preflightZip(bytes);
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            formatter.setUseCachedValuesForFormulaCells(true);
            StringBuilder out = new StringBuilder();
            List<CellSpan> cells = new ArrayList<>();
            boolean complete = true;
            for (Sheet sheet : workbook) {
                String sheetName = new CellReference(sheet.getSheetName(), 0, 0, false, false).formatAsString();
                String prefix = sheetName.substring(0, sheetName.lastIndexOf('!') + 1);
                out.append("[sheet ").append(sheet.getSheetName()).append("]\n");
                int remaining = Math.max(0, cellLimit - cells.size());
                int read = 0;
                String skippedStart = null, skippedEnd = null;
                for (Row row : sheet) {
                    for (Cell cell : row) {
                        if (cell.getCellType() == CellType.BLANK) continue;
                        String address = prefix + cell.getAddress().formatAsString();
                        if (read >= remaining || out.length() >= MAX_TEXT) {
                            if (skippedStart == null) skippedStart = address;
                            skippedEnd = address;
                            complete = false;
                            continue;
                        }
                        String formula = cell.getCellType() == CellType.FORMULA ? "=" + cell.getCellFormula() : null;
                        boolean unsaved = formula != null && noSavedResult(cell);
                        String value = unsaved ? "" : formatter.formatCellValue(cell);
                        int start = out.length();
                        out.append(address).append("\t").append(value.replace('\n', ' ').replace('\r', ' '));
                        if (formula != null) out.append("\tformula:").append(formula)
                                .append(unsaved ? "\t" + NO_SAVED_RESULT : "\t[cached]");
                        out.append('\n');
                        cells.add(new CellSpan(start, out.length() - 1, address, formula));
                        read++;
                    }
                }
                if (skippedStart != null) out.append("[" + IngestionText.get("unreadRange") + ": ")
                        .append(skippedStart).append(" — ").append(skippedEnd).append("]\n");
            }
            return new Result(out.toString(), List.copyOf(cells), complete);
        }
    }

    /**
     * True when an OOXML formula cell carries no saved result. POI reads a missing numeric cache as 0, which
     * would make an uncalculated balance look like a real saved 0. A string formula may legitimately cache "".
     * BIFF (.xls) always stores a result with the formula, so only XSSF cells can be missing one.
     */
    private static boolean noSavedResult(Cell cell) {
        if (!(cell instanceof org.apache.poi.xssf.usermodel.XSSFCell x)) return false;
        var ct = x.getCTCell();
        if (!ct.isSetV()) return true;
        String raw = ct.getV();
        return (raw == null || raw.isBlank()) && ct.getT() != org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType.STR;
    }

    /** Bound expanded OOXML before POI materializes its object graph; do not trust ZIP size metadata. */
    private static void preflightZip(byte[] bytes) throws Exception {
        if (bytes.length < 2 || bytes[0] != 'P' || bytes[1] != 'K') return;
        long expanded = 0;
        int entries = 0;
        int[] cells = {0};
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++entries > 2048) throw new EmailDocumentParser.LimitException();
                byte[] part = zip.readNBytes((int) (MAX_EXPANDED_BYTES - expanded + 1));
                expanded += part.length;
                if (expanded > MAX_EXPANDED_BYTES) throw new EmailDocumentParser.LimitException();
                if (entry.getName().startsWith("xl/worksheets/") && entry.getName().endsWith(".xml")) {
                    var parser = org.apache.poi.util.XMLHelper.newXMLReader();
                    parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                    parser.setContentHandler(new org.xml.sax.helpers.DefaultHandler() {
                        @Override public void startElement(String uri, String local, String qName, org.xml.sax.Attributes attributes)
                                throws org.xml.sax.SAXException {
                            if ("c".equals(local) && ++cells[0] > MAX_INPUT_CELLS)
                                throw new org.xml.sax.SAXException(new EmailDocumentParser.LimitException());
                        }
                    });
                    try {
                        parser.parse(new org.xml.sax.InputSource(new ByteArrayInputStream(part)));
                    } catch (org.xml.sax.SAXException e) {
                        if (e.getCause() instanceof EmailDocumentParser.LimitException limit) throw limit;
                        throw e;
                    }
                }
            }
        }
    }
}
