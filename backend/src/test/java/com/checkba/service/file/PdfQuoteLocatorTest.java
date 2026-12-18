// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.file;

import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.pdfbox.Loader;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** PDF 引文定位（dev-board#2506）：夹具在测试里用 PDFBox 现画。 */
public class PdfQuoteLocatorTest {

    static final File CJK = new File("/System/Library/Fonts/STHeiti Light.ttc");

    /** 每个元素是一页；每页若干行，从 y=700 起每行下移 20pt，x=72。 */
    public static byte[] pdf(List<List<String>> pages) throws Exception {
        return pdf(pages, 0, null);
    }

    static byte[] pdf(List<List<String>> pages, int rotateLastPage, File cjkFont) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDFont font = cjkFont == null ? new PDType1Font(Standard14Fonts.FontName.HELVETICA) : cjk(doc, cjkFont);
            for (int i = 0; i < pages.size(); i++) {
                PDPage page = new PDPage(PDRectangle.A4);
                if (i == pages.size() - 1 && rotateLastPage != 0) page.setRotation(rotateLastPage);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    float y = 700;
                    for (String line : pages.get(i)) {
                        cs.beginText();
                        cs.setFont(font, 12);
                        cs.newLineAtOffset(72, y);
                        cs.showText(line);
                        cs.endText();
                        y -= 20;
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    static PDFont cjk(PDDocument doc, File file) throws Exception {
        TrueTypeCollection collection = new TrueTypeCollection(file);
        TrueTypeFont[] first = new TrueTypeFont[1];
        collection.processAllFonts(f -> { if (first[0] == null) first[0] = f; });
        return PDType0Font.load(doc, first[0], true);
    }

    @Test
    void quoteOnPageThreeGivesPageAndTopLeftRect() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Cover"), List.of("Recitals"),
                List.of("Intro line", "4.1 The Seller shall deliver the goods within ten days.")));
        PdfQuoteLocator.Result r = PdfQuoteLocator.locate(bytes, "The Seller shall deliver the goods", null, null);
        assertTrue(r.found());
        assertEquals(3, r.page());
        assertFalse(r.rotated());
        assertEquals(1, r.rects().size());
        PdfQuoteLocator.Rect rect = r.rects().get(0);
        assertEquals(3, rect.page());
        // 第二行基线 y=680（自下而上），A4 高 841.89：左上原点后顶边约在 0.18-0.2 之间
        assertTrue(rect.y() > 0.17 && rect.y() < 0.2, "y=" + rect.y());
        assertTrue(rect.x() > 0.1 && rect.x() < 0.2, "x=" + rect.x());
        assertTrue(rect.w() > 0.2 && rect.w() < 0.8, "w=" + rect.w());
        assertTrue(rect.h() > 0 && rect.h() < 0.05, "h=" + rect.h());
    }

    @Test
    void quoteBrokenAcrossLinesMatchesAndGivesOneRectPerLine() throws Exception {
        byte[] bytes = pdf(List.of(List.of("The Buyer shall pay the price", "within thirty days of delivery.")));
        PdfQuoteLocator.Result r = PdfQuoteLocator.locate(bytes, "pay the price within thirty days", null, null);
        assertEquals(1, r.page());
        assertEquals(2, r.rects().size());
        assertTrue(r.rects().get(1).y() > r.rects().get(0).y(), "第二行在第一行下面");
    }

    @Test
    void whitespaceCaseAndTypographicQuotesAreIgnored() throws Exception {
        byte[] bytes = pdf(List.of(List.of("the \"Effective Date\" means 1 May")));
        assertEquals(1, PdfQuoteLocator.locate(bytes, "THE \u201CEffective   Date\u201D\nmeans", null, null).page());
    }

    @Test
    void repeatedQuoteHonoursOccurrenceAndPageHint() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Penalty clause applies."), List.of("Nothing here."),
                List.of("Penalty clause applies again.")));
        assertEquals(1, PdfQuoteLocator.locate(bytes, "Penalty clause", null, null).page());
        assertEquals(3, PdfQuoteLocator.locate(bytes, "Penalty clause", null, 2).page());
        assertEquals(3, PdfQuoteLocator.locate(bytes, "Penalty clause", 3, null).page(), "定位符自带页码时先查那一页");
        // 第 5 处不存在：回落到提示页或全文第一处，不报找不到
        assertEquals(1, PdfQuoteLocator.locate(bytes, "Penalty clause", null, 5).page());
        assertEquals(3, PdfQuoteLocator.locate(bytes, "Penalty clause", 3, 5).page());
        // 提示页上没有：仍在全文里找
        assertEquals(1, PdfQuoteLocator.locate(bytes, "Penalty clause", 2, null).page());
    }

    @Test
    void rotatedPageGivesPageOnly() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Front"), List.of("Annex A signed by both parties")), 90, null);
        PdfQuoteLocator.Result r = PdfQuoteLocator.locate(bytes, "signed by both parties", null, null);
        assertEquals(2, r.page());
        assertTrue(r.rotated());
        assertTrue(r.rects().isEmpty(), "旋转页不画框");
    }

    @Test
    void notFoundIsNotAnError() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Only this sentence.")));
        PdfQuoteLocator.Result r = PdfQuoteLocator.locate(bytes, "arbitration in Geneva", null, null);
        assertFalse(r.found());
        assertNull(r.page());
        assertTrue(r.rects().isEmpty());
        assertFalse(PdfQuoteLocator.locate(bytes, "   ", null, null).found());
    }

    @Test
    void scannedPdfWithoutTextLayerIsNotFoundWithoutException() throws Exception {
        byte[] bytes;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.addRect(72, 600, 300, 100); // 只有图形，没有文字层（等同扫描件）
                cs.fill();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            bytes = out.toByteArray();
        }
        assertFalse(PdfQuoteLocator.locate(bytes, "股权转让协议", null, null).found());
    }

    @Test
    void chineseQuoteAcrossLines() throws Exception {
        Assumptions.assumeTrue(CJK.isFile(), "needs a CJK TrueType font on this machine");
        byte[] bytes = pdf(List.of(List.of("封面"), List.of("第四条 付款", "甲方应于收到发票后十日内", "支付全部价款。")), 0, CJK);
        PdfQuoteLocator.Result r = PdfQuoteLocator.locate(bytes, "甲方应于收到发票后十日内支付全部价款", null, null);
        assertEquals(2, r.page());
        assertEquals(2, r.rects().size());
    }

    @Test
    void pageCapStopsTheScanAndSaysTruncated() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Cover"), List.of("Recitals"), List.of("Late clause on page three.")));
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PdfQuoteLocator.Result capped = PdfQuoteLocator.locate(doc, "Late clause", null, null, 2, 10_000);
            assertFalse(capped.found(), "第 3 页超出页数上限，不查");
            assertTrue(capped.truncated());
            assertTrue(capped.hasText());
            // 超出上限的页码提示也不理会
            assertFalse(PdfQuoteLocator.locate(doc, "Late clause", 3, null, 2, 10_000).found());
            PdfQuoteLocator.Result full = PdfQuoteLocator.locate(doc, "Late clause", null, null, 3, 10_000);
            assertEquals(3, full.page());
            assertFalse(full.truncated());
        }
    }

    @Test
    void timeBudgetStopsTheScanWithoutThrowing() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Cover"), List.of("Clause")));
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PdfQuoteLocator.Result r = PdfQuoteLocator.locate(doc, "Clause", 2, null, 100, -1);
            assertFalse(r.found());
            assertTrue(r.truncated());
        }
    }

    @Test
    void hasTextTellsScansApartFromMisses() throws Exception {
        PdfQuoteLocator.Result miss = PdfQuoteLocator.locate(pdf(List.of(List.of("Only this sentence."))), "arbitration", null, null);
        assertFalse(miss.found());
        assertTrue(miss.hasText());
        PdfQuoteLocator.Result blank = PdfQuoteLocator.locate(pdf(List.of(List.of(), List.of())), "arbitration", null, null);
        assertFalse(blank.found());
        assertFalse(blank.hasText(), "没有文字层");
        // 提示页单独抽过、全文扫描跳过它时，提示页上的文字仍算数
        PdfQuoteLocator.Result hinted = PdfQuoteLocator.locate(pdf(List.of(List.of(), List.of("Some text"))), "arbitration", 2, null);
        assertTrue(hinted.hasText());
    }

    @Test
    void decomposedAccentsMatchPrecomposedText() throws Exception {
        byte[] bytes = pdf(List.of(List.of("Le d\u00e9biteur paiera la cr\u00e9ance.")));
        // 引文是分解形（e + U+0301），页面是合成形 é
        assertEquals(1, PdfQuoteLocator.locate(bytes, "de\u0301biteur paiera la cre\u0301ance", null, null).page());
        assertEquals(PdfQuoteLocator.fold("\u00e9"), PdfQuoteLocator.fold("e\u0301"));
    }

    @Test
    void foldDropsWhitespaceAndNormalisesWidth() {
        assertEquals("abc(1)", PdfQuoteLocator.fold(" A B\u3000C\n（１）"));
        assertEquals("fi'\"-", PdfQuoteLocator.fold("\uFB01\u2019\u201D\u2014"));
    }
}
