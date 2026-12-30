// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Small Word files with tracked changes, written the way Word writes them. */
public final class TrackedDocx {

    private static final String BY = " w:id=\"1\" w:author=\"对方律师\" w:date=\"2026-12-20T08:00:00Z\"";

    private TrackedDocx() {}

    public static byte[] of(String body) throws Exception {
        return ofParts(java.util.Map.of("word/document.xml", part("document", "<w:body>" + body + "</w:body>")));
    }

    /** The content of one part: {@code root} is document, hdr, ftr, footnotes or endnotes. */
    public static String part(String root, String inner) {
        return "<w:" + root + " xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" + inner + "</w:" + root + ">";
    }

    /** A file made of these parts, whatever they hold. */
    public static byte[] ofParts(java.util.Map<String, String> parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            put(z, "[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>");
            put(z, "_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\""
                    + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>");
            for (var part : parts.entrySet()) put(z, part.getKey(), part.getValue());
        }
        return out.toByteArray();
    }

    /** The same file with one more part, above the size at which reading gives up on marking the changes. */
    public static byte[] withOversizedPart(byte[] docx) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(docx)); ZipOutputStream z = new ZipOutputStream(out)) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; z.closeEntry()) {
                z.putNextEntry(new ZipEntry(e.getName()));
                zin.transferTo(z);
            }
            z.putNextEntry(new ZipEntry("customXml/scan.xml"));
            byte[] block = new byte[1024 * 1024];
            new java.util.Random(1).nextBytes(block);
            for (int i = 0; i < 65; i++) z.write(block);
            z.closeEntry();
        }
        return out.toByteArray();
    }

    public static String run(String t) { return "<w:r><w:t xml:space=\"preserve\">" + t + "</w:t></w:r>"; }

    public static String del(String t) { return "<w:del" + BY + "><w:r><w:delText xml:space=\"preserve\">" + t + "</w:delText></w:r></w:del>"; }

    public static String ins(String t) { return "<w:ins" + BY + ">" + run(t) + "</w:ins>"; }

    public static String p(String pPr, String inner) { return "<w:p><w:pPr>" + pPr + "</w:pPr>" + inner + "</w:p>"; }

    /** A paragraph deleted or inserted as a whole: its end mark is tracked too. */
    public static String whole(String kind, String pPrChange, String inner) {
        return p("<w:rPr><w:" + kind + BY + "/></w:rPr>" + pPrChange, inner);
    }

    public static String formatChange() {
        return "<w:pPrChange" + BY + "><w:pPr><w:jc w:val=\"left\"/></w:pPr></w:pPrChange>";
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(content.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }
}
