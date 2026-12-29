// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;

class SampleDocumentsTest {

    @Test
    void contractOpensAndSaysItIsInvented() throws Exception {
        try (var doc = new XWPFDocument(new ByteArrayInputStream(SampleDocuments.of("contract").content()))) {
            String text = doc.getParagraphs().stream().map(p -> p.getText()).reduce("", (a, b) -> a + "\n" + b);
            assertTrue(text.contains("设备采购合同"));
            assertTrue(text.contains("虚构示例"));
        }
        assertEquals("docx", SampleDocuments.of("contract").fileType());
    }

    @Test
    void scanHasNoTextLayer() throws Exception {
        try (var pdf = Loader.loadPDF(SampleDocuments.of("scan").content())) {
            assertEquals(1, pdf.getNumberOfPages());
            assertTrue(new PDFTextStripper().getText(pdf).isBlank());
        }
    }

    @Test
    void unknownKindIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> SampleDocuments.of("../application"));
        assertThrows(IllegalArgumentException.class, () -> SampleDocuments.of(null));
    }
}
