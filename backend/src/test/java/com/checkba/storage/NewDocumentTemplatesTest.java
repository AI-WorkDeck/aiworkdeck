// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import com.checkba.storage.NewDocumentTemplates.Paper;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;

import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2022: new Word/Excel files follow the user's paper size; new decks are 16:9 with a title slide. */
class NewDocumentTemplatesTest {

    @ParameterizedTest(name = "region={0} lang={1} -> {2}")
    @CsvSource(nullValues = "null", value = {
            "US, zh-CN, LETTER",
            "us, en-US, LETTER",
            "CA, en-US, LETTER",
            "SG, en-US, A4",
            "HK, en-US, A4",
            "GB, en-US, A4",
            "AU, en-US, A4",
            "CN, zh-CN, A4",
            "CN, en-US, A4",
            "TW, zh-TW, A4",
            "JP, ja-JP, A4",
            "null, en-US, LETTER",
            "'', en-US, LETTER",
            "null, zh-CN, A4",
            "null, de-DE, A4",
            "null, null, A4",
    })
    void paperFollowsRegionThenLanguage(String region, String lang, Paper expected) {
        assertEquals(expected, NewDocumentTemplates.paperFor(region, lang));
    }

    private static LocalFileStorageService storage(Path root, Paper paper) {
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        props.getLocal().setTemplatePath(root.resolve("no-such-template.docx").toString());
        LocalFileStorageService s = new LocalFileStorageService(new ProjectStorageResolver(props, null));
        s.setPaperSource(() -> paper);
        return s;
    }

    @ParameterizedTest
    @EnumSource(Paper.class)
    void newWordDocumentHasThePaperSizeAndNormalMargins(Paper paper, @TempDir Path root) throws Exception {
        LocalFileStorageService storage = storage(root, paper);
        storage.createFromTemplate("projects/1/New document.docx");

        try (var in = storage.load("projects/1/New document.docx").getInputStream();
             XWPFDocument doc = new XWPFDocument(in)) {
            CTSectPr sect = doc.getDocument().getBody().getSectPr();
            assertNotNull(sect, "a new document must carry its own section/page size");
            long w = ((Number) sect.getPgSz().getW()).longValue();
            long h = ((Number) sect.getPgSz().getH()).longValue();
            if (paper == Paper.A4) {
                assertEquals(11906, w);
                assertEquals(16838, h);
            } else {
                assertEquals(12240, w);
                assertEquals(15840, h);
            }
            for (Object m : List.of(sect.getPgMar().getTop(), sect.getPgMar().getBottom(),
                    sect.getPgMar().getLeft(), sect.getPgMar().getRight())) {
                assertEquals(1440, ((Number) m).longValue(), "2.54 cm margins (Page Setup › Normal)");
            }
            assertEquals(1, doc.getParagraphs().size());
            assertEquals("", doc.getParagraphs().get(0).getText());
        }
        // dev-board#2357: without it the first save in the editor changes 10.5 pt to 11
        try (var in = storage.load("projects/1/New document.docx").getInputStream()) {
            assertEquals(21, com.checkba.util.DocxDefaultsTest.defaultHalfPoints(in));
        }
    }

    @ParameterizedTest
    @EnumSource(Paper.class)
    void newWorkbookPrintsOnThePaperSize(Paper paper, @TempDir Path root) throws Exception {
        LocalFileStorageService storage = storage(root, paper);
        storage.createFromTemplate("projects/1/New workbook.xlsx");

        try (var in = storage.load("projects/1/New workbook.xlsx").getInputStream();
             XSSFWorkbook book = new XSSFWorkbook(in)) {
            assertEquals(1, book.getNumberOfSheets());
            assertEquals(0, book.getSheetAt(0).getPhysicalNumberOfRows());
            short expected = paper == Paper.A4 ? PrintSetup.A4_PAPERSIZE : PrintSetup.LETTER_PAPERSIZE;
            assertEquals(expected, book.getSheetAt(0).getPrintSetup().getPaperSize());
        }
    }

    @ParameterizedTest
    @EnumSource(Paper.class)
    void newPresentationIs16x9WithTitlePlaceholdersInsideTheSlide(Paper paper, @TempDir Path root) throws Exception {
        LocalFileStorageService storage = storage(root, paper);
        storage.createFromTemplate("projects/1/New presentation.pptx");

        try (var in = storage.load("projects/1/New presentation.pptx").getInputStream();
             XMLSlideShow deck = new XMLSlideShow(in)) {
            Dimension size = deck.getPageSize();
            assertEquals(960, size.width, "16:9 = 13.333 in wide");
            assertEquals(540, size.height);
            assertEquals(1, deck.getSlides().size());
            List<XSLFShape> shapes = deck.getSlides().get(0).getShapes();
            boolean title = false, subtitle = false;
            for (XSLFShape s : shapes) {
                if (!(s instanceof XSLFTextShape t) || t.getTextType() == null) continue;
                Placeholder p = t.getTextType();
                title |= p == Placeholder.CENTERED_TITLE || p == Placeholder.TITLE;
                subtitle |= p == Placeholder.SUBTITLE;
                Rectangle2D a = t.getAnchor();
                assertTrue(a.getX() >= 0 && a.getMaxX() <= 960 && a.getY() >= 0 && a.getMaxY() <= 540,
                        "placeholder " + p + " must sit inside the slide: " + a);
                assertTrue(t.getText().isEmpty(), "placeholders start empty");
            }
            assertTrue(title, "slide 1 has a title placeholder");
            assertTrue(subtitle, "slide 1 has a subtitle placeholder");
        }
    }

    @Test
    void everyBundledTemplateIsOnTheClasspathWithNoAuthorOrDate() throws Exception {
        for (Paper p : Paper.values()) {
            for (String ext : List.of("docx", "xlsx", "pptx")) {
                try (var in = NewDocumentTemplates.open(NewDocumentTemplates.resourceFor(ext, p));
                     var pkg = org.apache.poi.openxml4j.opc.OPCPackage.open(in)) {
                    var props = pkg.getPackageProperties();
                    assertTrue(props.getCreatorProperty().isEmpty(), ext + " must not name an author: " + props.getCreatorProperty());
                    assertTrue(props.getCreatedProperty().isEmpty(), ext + " must not carry a creation date");
                }
            }
        }
    }
}
