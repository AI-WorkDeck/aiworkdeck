// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.poi.ooxml.POIXMLDocument;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class AigcFileMarkTest {

    static final String RECORD = "{\"Label\":\"1\",\"ContentProducer\":\"测试<公司>&\\\"甲\\\"\",\"ProduceID\":\"n-1\"}";

    /** A real, small file of each format, made by the library the product uses for it. */
    static byte[] sample(String ext) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        switch (ext) {
            case "docx" -> { try (var d = new XWPFDocument()) { d.createParagraph().createRun().setText("正文"); d.write(out); } }
            case "pptx" -> { try (var d = new XMLSlideShow()) { d.createSlide().createTextBox().setText("正文"); d.write(out); } }
            case "xlsx" -> { try (var d = new XSSFWorkbook()) { d.createSheet("表").createRow(0).createCell(0).setCellValue("正文"); d.write(out); } }
            case "pdf" -> { try (var d = new PDDocument()) { d.addPage(new PDPage()); d.save(out); } }
            case "png" -> ImageIO.write(new BufferedImage(5, 4, BufferedImage.TYPE_INT_RGB), "png", out);
            default -> throw new IllegalArgumentException(ext);
        }
        return out.toByteArray();
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx", "pdf", "png"})
    void everyFormatCarriesOneRecordAndMarkingAgainKeepsTheFirst(String ext) throws Exception {
        byte[] plain = sample(ext);
        assertNull(AigcFileMark.read(plain, ext));

        byte[] marked = AigcFileMark.write(plain, ext, RECORD);

        assertEquals(RECORD, AigcFileMark.read(marked, ext));
        assertSame(marked, AigcFileMark.write(marked, ext, "{\"Label\":\"1\",\"ProduceID\":\"other\"}"));
        // An image import that is replayed compares bytes. (A PDF gets a new file id with every update.)
        if (!ext.equals("pdf")) assertArrayEquals(marked, AigcFileMark.write(plain, ext, RECORD), "same file, same record, same bytes");
        assertEquals(RECORD, AigcFileMark.read(marked, ext.toUpperCase(java.util.Locale.ROOT)));
    }

    /** Read back the way a checker would: with the format's own library, at the place the guide names. */
    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx"})
    void officeFilesHaveItAsACustomPropertyAndEverythingElseIsUntouched(String ext) throws Exception {
        byte[] plain = sample(ext);
        byte[] marked = AigcFileMark.write(plain, ext, RECORD);

        try (POIXMLDocument doc = switch (ext) {
            case "docx" -> new XWPFDocument(new ByteArrayInputStream(marked));
            case "pptx" -> new XMLSlideShow(new ByteArrayInputStream(marked));
            default -> new XSSFWorkbook(new ByteArrayInputStream(marked));
        }) {
            var property = doc.getProperties().getCustomProperties().getProperty("AIGC");
            assertEquals(RECORD, property.getLpwstr());
            assertEquals("{D5CDD505-2E9C-101B-9397-08002B2CF9AE}", property.getFmtid());
            assertTrue(property.getPid() >= 2);
        }
        Map<String, byte[]> before = entries(plain);
        Map<String, byte[]> after = entries(marked);
        for (var e : before.entrySet()) {
            if (e.getKey().equals("[Content_Types].xml") || e.getKey().equals("_rels/.rels")
                    || e.getKey().equals("docProps/custom.xml")) continue;
            assertArrayEquals(e.getValue(), after.get(e.getKey()), e.getKey());
        }
        assertEquals(before.keySet().iterator().next(), after.keySet().iterator().next(), "order of entries kept");
    }

    /** The blank docx of doc_create is a bare docx4j package. */
    @Test
    void aBareDocx4jPackageTakesTheRecord() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WordprocessingMLPackage.createPackage().save(out);
        byte[] marked = AigcFileMark.write(out.toByteArray(), "docx", RECORD);
        assertEquals(RECORD, AigcFileMark.read(marked, "docx"));
        var pkg = WordprocessingMLPackage.load(new ByteArrayInputStream(marked));
        assertNotNull(pkg.getDocPropsCustomPart());
    }

    @Test
    void customPropertiesTheFileAlreadyHasStay() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var d = new XWPFDocument()) {
            d.getProperties().getCustomProperties().addProperty("案号", "A-1");
            d.getProperties().getCustomProperties().addProperty("页数", 7);
            d.write(out);
        }
        byte[] marked = AigcFileMark.write(out.toByteArray(), "docx", RECORD);
        try (var d = new XWPFDocument(new ByteArrayInputStream(marked))) {
            var custom = d.getProperties().getCustomProperties();
            assertEquals("A-1", custom.getProperty("案号").getLpwstr());
            assertEquals(7, custom.getProperty("页数").getI4());
            assertEquals(RECORD, custom.getProperty("AIGC").getLpwstr());
            long distinct = custom.getUnderlyingProperties().getPropertyList().stream().map(p -> p.getPid()).distinct().count();
            assertEquals(3, distinct);
        }
    }

    @Test
    void thePdfKeepsItsBytesAndItsOtherInformation() throws Exception {
        for (boolean withInfo : new boolean[]{false, true}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (var d = new PDDocument()) {
                d.addPage(new PDPage());
                if (withInfo) d.getDocumentInformation().setTitle("标题");
                d.save(out);
            }
            byte[] plain = out.toByteArray();
            byte[] marked = AigcFileMark.write(plain, "pdf", RECORD);
            assertArrayEquals(plain, Arrays.copyOf(marked, plain.length), "incremental update");
            try (var d = Loader.loadPDF(marked)) {
                assertEquals(1, d.getNumberOfPages());
                assertEquals(withInfo ? "标题" : null, d.getDocumentInformation().getTitle());
                assertEquals(RECORD, d.getDocumentInformation().getCustomMetadataValue("AIGC"));
            }
        }
    }

    @Test
    void thePngStillDecodesAndHasTheXmpElementOfTheGuide() throws Exception {
        byte[] marked = AigcFileMark.write(sample("png"), "png", RECORD);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(marked));
        assertEquals(5, image.getWidth());
        String raw = new String(marked, StandardCharsets.UTF_8);
        assertTrue(raw.contains("XML:com.adobe.xmp"));
        assertTrue(raw.contains("xmlns:TC260=\"http://www.tc260.org.cn/ns/AIGC/1.0/\"><TC260:AIGC>{\"Label\":\"1\""));
    }

    @Test
    void anImageWithSomeoneElsesXmpIsLeftAlone() throws Exception {
        byte[] marked = AigcFileMark.write(sample("png"), "png", RECORD);
        // Same length, so the chunk stays well formed; only the element name is another one.
        byte[] other = new String(marked, StandardCharsets.ISO_8859_1).replace("TC260:AIGC", "TC260:OTHE")
                .getBytes(StandardCharsets.ISO_8859_1);
        assertNull(AigcFileMark.read(other, "png"));
        assertSame(other, AigcFileMark.write(other, "png", RECORD));
    }

    /** The user's file matters more than the record: anything unreadable comes back as it went in, without an exception. */
    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx", "pdf", "png", "md", "svg"})
    void whatCannotBeMarkedComesBackUnchanged(String ext) {
        for (byte[] bytes : new byte[][]{{}, "not such a file".getBytes(StandardCharsets.UTF_8), new byte[64]}) {
            assertSame(bytes, AigcFileMark.write(bytes, ext, RECORD));
            assertNull(AigcFileMark.read(bytes, ext));
        }
    }

    @Test
    void anEncryptedPdfIsLeftAlone() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var d = new PDDocument()) {
            d.addPage(new PDPage());
            d.protect(new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy("owner", "",
                    new org.apache.pdfbox.pdmodel.encryption.AccessPermission()));
            d.save(out);
        }
        byte[] locked = out.toByteArray();
        assertSame(locked, AigcFileMark.write(locked, "pdf", RECORD));
    }

    private static Map<String, byte[]> entries(byte[] zip) throws Exception {
        Map<String, byte[]> all = new LinkedHashMap<>();
        try (var in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (var e = in.getNextEntry(); e != null; e = in.getNextEntry()) all.put(e.getName(), in.readAllBytes());
        }
        return all;
    }
}
