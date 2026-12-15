// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.xslf.usermodel.SlideLayout;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSheet;
import org.apache.poi.xslf.usermodel.XSLFSlideLayout;
import org.apache.poi.xslf.usermodel.XSLFSlideMaster;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;

import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Regenerates the bundled blank templates in {@code src/main/resources/new-document/} (dev-board#2022).
 * Run: {@code mvn -Dtest=NewDocumentTemplatesGenerator -Dawd.regenNewDocTemplates=true test}.
 * {@link NewDocumentTemplatesTest} checks what the committed files contain.
 */
class NewDocumentTemplatesGenerator {

    /** 2.54 cm = 1 inch on every side: the editor's Page Setup "Normal" preset. */
    static final int MARGIN_TWIPS = 1440;
    static final int A4_W = 11906, A4_H = 16838;
    static final int LETTER_W = 12240, LETTER_H = 15840;

    @Test
    @EnabledIfSystemProperty(named = "awd.regenNewDocTemplates", matches = "true")
    void regenerate() throws Exception {
        Path dir = Paths.get("src/main/resources/new-document");
        Files.createDirectories(dir);
        // Word default size follows the interface language (dev-board#2357): -zh 10.5 pt, plain 11 pt.
        writeDocx(dir.resolve("blank-a4.docx"), A4_W, A4_H, "en-US");
        writeDocx(dir.resolve("blank-letter.docx"), LETTER_W, LETTER_H, "en-US");
        writeDocx(dir.resolve("blank-a4-zh.docx"), A4_W, A4_H, "zh-CN");
        writeDocx(dir.resolve("blank-letter-zh.docx"), LETTER_W, LETTER_H, "zh-CN");
        writeXlsx(dir.resolve("blank-a4.xlsx"), PrintSetup.A4_PAPERSIZE);
        writeXlsx(dir.resolve("blank-letter.xlsx"), PrintSetup.LETTER_PAPERSIZE);
        writePptx(dir.resolve("blank-16x9.pptx"));
    }

    private static void writeDocx(Path out, int w, int h, String language) throws Exception {
        try (XWPFDocument doc = com.checkba.util.DocxDefaults.apply(new XWPFDocument(), language); OutputStream os = Files.newOutputStream(out)) {
            doc.createParagraph();
            CTSectPr sect = doc.getDocument().getBody().addNewSectPr();
            CTPageSz size = sect.addNewPgSz();
            size.setW(BigInteger.valueOf(w));
            size.setH(BigInteger.valueOf(h));
            CTPageMar mar = sect.addNewPgMar();
            BigInteger m = BigInteger.valueOf(MARGIN_TWIPS);
            mar.setTop(m);
            mar.setBottom(m);
            mar.setLeft(m);
            mar.setRight(m);
            mar.setHeader(BigInteger.valueOf(720));
            mar.setFooter(BigInteger.valueOf(720));
            mar.setGutter(BigInteger.ZERO);
            anonymous(doc);
            doc.write(os);
        }
    }

    /**
     * POI stamps creator "Apache POI" and the generation time; every lawyer's new document would
     * carry them in File › Properties. A blank template has no author and no creation date.
     */
    private static void anonymous(org.apache.poi.ooxml.POIXMLDocument doc) {
        var core = doc.getProperties().getCoreProperties().getUnderlyingProperties();
        core.setCreatorProperty(java.util.Optional.empty());
        core.setCreatedProperty(java.util.Optional.<java.util.Date>empty());
    }

    private static void writeXlsx(Path out, short paper) throws Exception {
        try (XSSFWorkbook book = new XSSFWorkbook(); OutputStream os = Files.newOutputStream(out)) {
            book.createSheet("Sheet1").getPrintSetup().setPaperSize(paper);
            anonymous(book);
            book.write(os);
        }
    }

    /**
     * POI's default deck is 4:3. Widen it to 16:9 (13.333 × 7.5 in) and stretch every master/layout
     * shape horizontally, the way PowerPoint rescales when the slide size changes, so placeholders
     * stay inside the slide. Slide 1 uses the Title layout with its title and subtitle placeholders.
     */
    private static void writePptx(Path out) throws Exception {
        try (XMLSlideShow deck = new XMLSlideShow(); OutputStream os = Files.newOutputStream(out)) {
            Dimension old = deck.getPageSize();
            double sx = 960.0 / old.getWidth();
            deck.setPageSize(new Dimension(960, 540));
            for (XSLFSlideMaster master : deck.getSlideMasters()) {
                stretch(master, sx);
                for (XSLFSlideLayout layout : master.getSlideLayouts()) stretch(layout, sx);
            }
            XSLFSlideLayout title = deck.getSlideMasters().get(0).getLayout(SlideLayout.TITLE);
            // POI copies the layout's prompt text ("Click to edit…") into the slide; a real new slide
            // has empty placeholders and shows the layout prompt only as a hint.
            for (XSLFShape shape : deck.createSlide(title).getShapes()) {
                if (shape instanceof XSLFTextShape ts) { ts.clearText(); ts.addNewTextParagraph(); } // txBody needs one <a:p>
            }
            anonymous(deck);
            deck.write(os);
        }
    }

    private static void stretch(XSLFSheet sheet, double sx) {
        for (XSLFShape shape : sheet.getShapes()) {
            if (!(shape instanceof XSLFTextShape ts)) continue;
            Rectangle2D a = ts.getAnchor();
            if (a == null) continue;
            ts.setAnchor(new Rectangle2D.Double(a.getX() * sx, a.getY(), a.getWidth() * sx, a.getHeight()));
        }
    }
}
