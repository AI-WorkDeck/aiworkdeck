// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The visible label on new Word, PowerPoint and Excel files, and taking it out again (dev-board#3062). */
class AigcVisibleMarkFormatsTest {

    private static final Rectangle BOTTOM_RIGHT = new Rectangle(820, 480, 120, 40), BOTTOM_LEFT = new Rectangle(10, 480, 120, 40),
            TOP_RIGHT = new Rectangle(820, 10, 120, 40), TOP_LEFT = new Rectangle(10, 10, 120, 40);

    private interface Save { void to(ByteArrayOutputStream out) throws Exception; }

    private static byte[] bytes(Save save) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        save.to(out);
        return out.toByteArray();
    }

    private static byte[] deck(Consumer<XSLFSlide> first) throws Exception {
        try (XMLSlideShow show = new XMLSlideShow()) {
            show.setPageSize(new Dimension(960, 540));
            first.accept(show.createSlide());
            show.createSlide();
            return bytes(show::write);
        }
    }

    private static void text(XSLFSlide slide, Rectangle at) {
        XSLFTextBox box = slide.createTextBox();
        box.setAnchor(at);
        box.setText("正文");
    }

    private static XMLSlideShow show(byte[] file) throws Exception { return new XMLSlideShow(new ByteArrayInputStream(file)); }

    private static List<XSLFShape> labels(XSLFSlide slide) {
        return slide.getShapes().stream().filter(s -> "AI生成内容".equals(s.getShapeName())).toList();
    }

    private static byte[] added(byte[] file, String ext) {
        assertFalse(AigcVisibleMark.on(file, ext));
        byte[] shown = AigcVisibleMark.add(file, ext);
        assertNotSame(file, shown);
        assertTrue(AigcVisibleMark.on(shown, ext));
        assertSame(shown, AigcVisibleMark.add(shown, ext), "one label is enough");
        return shown;
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx"})
    @DisplayName("加上再去掉：回到没有标识的样子，隐藏标识还在，读得出来")
    void takingItOutLeavesTheHiddenRecord(String ext) throws Exception {
        byte[] marked = AigcTestLabels.marked(added(AigcTestLabels.sample(ext), ext), ext, "n-1");
        assertTrue(AigcVisibleMark.on(marked, ext));
        byte[] plain = AigcVisibleMark.remove(marked, ext);
        assertFalse(AigcVisibleMark.on(plain, ext));
        assertEquals("n-1", AigcTestLabels.numberIn(plain, ext));
        assertSame(plain, AigcVisibleMark.remove(plain, ext));
        byte[] before = AigcTestLabels.marked(AigcTestLabels.sample(ext), ext, "n-1");
        assertEquals(AigcVisibleMarkTest.parts(before).keySet(), AigcVisibleMarkTest.parts(plain).keySet());
        open(plain, ext);
    }

    private static void open(byte[] file, String ext) throws Exception {
        var in = new ByteArrayInputStream(file);
        (switch (ext) {
            case "docx" -> new XWPFDocument(in);
            case "pptx" -> new XMLSlideShow(in);
            default -> new XSSFWorkbook(in);
        }).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx"})
    @DisplayName("坏文件、别的格式原样返回")
    void aFileThatCannotTakeItComesBackAsItWas(String ext) {
        for (byte[] file : new byte[][]{{1, 2, 3}, AigcTestLabels.sample("pdf"), AigcTestLabels.sample("docx".equals(ext) ? "xlsx" : "docx")}) {
            assertSame(file, AigcVisibleMark.add(file, ext));
            assertSame(file, AigcVisibleMark.remove(file, ext));
            assertFalse(AigcVisibleMark.on(file, ext));
        }
    }

    // ---------------------------------------------------------------- PowerPoint

    @Test
    @DisplayName("PPT：依次用右下、左下、右上、左上的空角，只动第一页，不盖住任何内容")
    void theLabelTakesTheFirstFreeCorner() throws Exception {
        Rectangle[] corners = {BOTTOM_RIGHT, BOTTOM_LEFT, TOP_RIGHT, TOP_LEFT};
        for (int taken = 0; taken < corners.length; taken++) {
            int n = taken;
            try (XMLSlideShow show = show(added(deck(slide -> { for (int i = 0; i < n; i++) text(slide, corners[i]); }), "pptx"))) {
                assertEquals(2, show.getSlides().size());
                assertTrue(labels(show.getSlides().get(1)).isEmpty());
                Rectangle2D at = labels(show.getSlides().get(0)).get(0).getAnchor();
                assertTrue(corners[n].contains(at.getCenterX(), at.getCenterY()) || corners[n].intersects(at), "corner " + n + ": " + at);
                for (int i = 0; i < n; i++) assertFalse(corners[i].intersects(at), "covers " + i);
                assertTrue(new Rectangle(0, 0, 960, 540).contains(at));
            }
        }
    }

    @Test
    @DisplayName("PPT：四个角都有内容时末尾加一页只写标识，原来的页不动；去掉时整页删掉")
    void withEveryCornerTakenThereIsALastSlide() throws Exception {
        byte[] full = deck(slide -> { for (Rectangle r : List.of(BOTTOM_RIGHT, BOTTOM_LEFT, TOP_RIGHT, TOP_LEFT)) text(slide, r); });
        byte[] shown = added(full, "pptx");
        try (XMLSlideShow show = show(shown)) {
            assertEquals(3, show.getSlides().size());
            assertEquals(1, show.getSlides().get(2).getShapes().size());
            assertEquals("AI生成内容", ((XSLFTextShape) labels(show.getSlides().get(2)).get(0)).getText());
            assertNotNull(show.getSlides().get(2).getSlideLayout());
        }
        assertArrayEquals(AigcVisibleMarkTest.parts(full).get("ppt/slides/slide1.xml"), AigcVisibleMarkTest.parts(shown).get("ppt/slides/slide1.xml"));
        byte[] plain = AigcVisibleMark.remove(shown, "pptx");
        assertEquals(AigcVisibleMarkTest.parts(full).keySet(), AigcVisibleMarkTest.parts(plain).keySet());
        try (XMLSlideShow show = show(plain)) { assertEquals(2, show.getSlides().size()); }
    }

    @Test
    @DisplayName("PPT：分了节的文件，加的那页进最后一节，去掉时一起清掉")
    void theLastSlideJoinsTheLastSection() throws Exception {
        String p14 = "http://schemas.microsoft.com/office/powerpoint/2010/main", part = "ppt/presentation.xml";
        byte[] full = deck(slide -> { for (Rectangle r : List.of(BOTTOM_RIGHT, BOTTOM_LEFT, TOP_RIGHT, TOP_LEFT)) text(slide, r); });
        String xml = new String(AigcVisibleMarkTest.parts(full).get(part), StandardCharsets.UTF_8);
        String ext = "<p:extLst><p:ext uri=\"{521415D9-36F7-43E2-AB2F-B90AF26B5E84}\"><p14:sectionLst xmlns:p14=\"" + p14 + "\">"
                + "<p14:section name=\"一\" id=\"{11111111-1111-1111-1111-111111111111}\"><p14:sldIdLst><p14:sldId id=\"256\"/></p14:sldIdLst></p14:section>"
                + "<p14:section name=\"二\" id=\"{22222222-2222-2222-2222-222222222222}\"><p14:sldIdLst><p14:sldId id=\"257\"/></p14:sldIdLst></p14:section></p14:sectionLst></p:ext></p:extLst>";
        byte[] sections = AigcVisibleMarkTest.with(full, part, xml.replace("</p:presentation>", ext + "</p:presentation>"));
        byte[] shown = added(sections, "pptx");
        String after = new String(AigcVisibleMarkTest.parts(shown).get(part), StandardCharsets.UTF_8);
        assertTrue(after.contains("<p14:sldId id=\"257\"/><p14:sldId id=\"258\"/>"), after);
        String plain = new String(AigcVisibleMarkTest.parts(AigcVisibleMark.remove(shown, "pptx")).get(part), StandardCharsets.UTF_8);
        assertFalse(plain.contains("258"), plain);
        assertTrue(plain.contains("<p14:sldId id=\"257\"/>"));
    }

    @Test
    @DisplayName("PPT：满页图片算内容；没有字的满页色块只当背景")
    void aFullPagePictureIsContentAndAPlainRectangleIsNot() throws Exception {
        Rectangle page = new Rectangle(0, 0, 960, 540);
        byte[] colour = deck(slide -> {
            XSLFAutoShape shape = slide.createAutoShape();
            shape.setShapeType(ShapeType.RECT);
            shape.setAnchor(page);
        });
        try (XMLSlideShow show = show(added(colour, "pptx"))) {
            List<XSLFShape> shapes = show.getSlides().get(0).getShapes();
            assertEquals("AI生成内容", shapes.get(shapes.size() - 1).getShapeName(), "above the background");
        }
        byte[] photo = deck(slide -> slide.createPicture(slide.getSlideShow().addPicture(AigcTestLabels.sample("png"),
                org.apache.poi.sl.usermodel.PictureData.PictureType.PNG)).setAnchor(page));
        try (XMLSlideShow show = show(added(photo, "pptx"))) {
            assertEquals(3, show.getSlides().size());
        }
    }

    @Test
    @DisplayName("PPT：细线和转了方向的形状也算占位")
    void linesAndTurnedShapesTakeRoom() throws Exception {
        byte[] file = deck(slide -> {
            slide.createConnector().setAnchor(new Rectangle(700, 520, 250, 0));
            XSLFTextBox turned = slide.createTextBox();
            turned.setText("竖排");
            turned.setAnchor(new Rectangle(-150, 380, 400, 20));
            turned.setRotation(90);
        });
        try (XMLSlideShow show = show(added(file, "pptx"))) {
            Rectangle2D at = labels(show.getSlides().get(0)).get(0).getAnchor();
            assertTrue(at.getY() > 500 ? at.getMaxX() < 700 && !new Rectangle(40, 190, 20, 400).intersects(at) : at.getX() > 800, at.toString());
        }
    }

    @Test
    @DisplayName("PPT：用户改过那行字，就不动")
    void anEditedLabelIsTheUsersOwn() throws Exception {
        try (XMLSlideShow show = show(added(deck(s -> {}), "pptx"))) {
            ((XSLFTextShape) labels(show.getSlides().get(0)).get(0)).setText("AI生成内容，已由张三核对");
            byte[] edited = bytes(show::write);
            assertFalse(AigcVisibleMark.on(edited, "pptx"));
            assertSame(edited, AigcVisibleMark.remove(edited, "pptx"));
        }
    }

    // ---------------------------------------------------------------- Excel

    private static byte[] book(Consumer<XSSFWorkbook> fill) throws Exception {
        try (XSSFWorkbook book = new XSSFWorkbook()) {
            fill.accept(book);
            return bytes(book::write);
        }
    }

    @Test
    @DisplayName("Excel：末尾多一张表，原来的表一字节不动，打开仍停在原来那张")
    void theLabelIsASheetOfItsOwn() throws Exception {
        byte[] plain = book(book -> {
            var sheet = book.createSheet("费用");
            for (int i = 0; i < 3; i++) sheet.createRow(i).createCell(0).setCellValue(i);
            sheet.createRow(3).createCell(0).setCellFormula("SUM(A1:A3)");
            book.createSheet("明细").createRow(0).createCell(0).setCellFormula("费用!A4");
            var name = book.createName();
            name.setNameName("合计");
            name.setRefersToFormula("费用!$A$4");
            book.setActiveSheet(1);
        });
        byte[] shown = added(plain, "xlsx");
        var before = AigcVisibleMarkTest.parts(plain);
        var after = AigcVisibleMarkTest.parts(shown);
        for (String part : List.of("xl/worksheets/sheet1.xml", "xl/worksheets/sheet2.xml")) assertArrayEquals(before.get(part), after.get(part), part);
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(shown))) {
            assertEquals(3, book.getNumberOfSheets());
            assertEquals("AI生成内容", book.getSheetName(2));
            assertEquals("AI生成内容", book.getSheetAt(2).getRow(0).getCell(0).getStringCellValue());
            assertEquals(1, book.getActiveSheetIndex());
            assertEquals(3, book.getCreationHelper().createFormulaEvaluator().evaluate(book.getSheetAt(1).getRow(0).getCell(0)).getNumberValue());
        }
        assertEquals(before.keySet(), AigcVisibleMarkTest.parts(AigcVisibleMark.remove(shown, "xlsx")).keySet());
    }

    @Test
    @DisplayName("Excel：已有同名表时换个名字；表里写了别的就不动")
    void aSheetOfThatNameOrWithMoreInItIsTheUsersOwn() throws Exception {
        byte[] taken = book(book -> book.createSheet("AI生成内容").createRow(0).createCell(0).setCellValue("清单"));
        byte[] shown = added(taken, "xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(shown))) {
            assertEquals(2, book.getNumberOfSheets());
            book.getSheetAt(1).createRow(5).createCell(2).setCellValue("用户写的");
            byte[] edited = bytes(book::write);
            assertFalse(AigcVisibleMark.on(edited, "xlsx"));
            assertSame(edited, AigcVisibleMark.remove(edited, "xlsx"));
        }
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(AigcVisibleMark.remove(shown, "xlsx")))) {
            assertEquals("清单", book.getSheetAt(0).getRow(0).getCell(0).getStringCellValue());
        }
    }

    // ---------------------------------------------------------------- Word

    @Test
    @DisplayName("Word：别的程序重新存过还认得；用户改过那一行就不动")
    void wordKeepsAnEditedLine() throws Exception {
        byte[] shown = added(AigcTestLabels.sample("docx"), "docx");
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(shown))) {
            byte[] saved = bytes(doc::write);
            assertTrue(AigcVisibleMark.on(saved, "docx"));
            assertNotSame(saved, AigcVisibleMark.remove(saved, "docx"));
            doc.getParagraphs().get(0).createRun().setText("（初稿）");
            byte[] edited = bytes(doc::write);
            assertSame(edited, AigcVisibleMark.remove(edited, "docx"));
        }
    }
}
