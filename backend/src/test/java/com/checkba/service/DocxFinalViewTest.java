// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#1967：「转为 PDF」按最终稿视图排版，不把未处理的修订痕迹印进 PDF。 */
class DocxFinalViewTest {
    static final String W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";

    /** 合成 DOCX：一处删除「DELETEDWORD」、一处插入「INSERTEDWORD」，由「AI WorkDeck」记录。 */
    static byte[] trackedDocx(String settingsExtra) throws Exception {
        String body = "<w:p><w:r><w:t xml:space=\"preserve\">Keep this. </w:t></w:r>"
                + "<w:del w:id=\"1\" w:author=\"AI WorkDeck\" w:date=\"2026-12-01T10:00:00Z\"><w:r><w:delText>DELETEDWORD </w:delText></w:r></w:del>"
                + "<w:ins w:id=\"2\" w:author=\"AI WorkDeck\" w:date=\"2026-12-01T10:00:00Z\"><w:r><w:t>INSERTEDWORD</w:t></w:r></w:ins></w:p>";
        return docx(body, settingsExtra);
    }

    static byte[] docx(String body, String settingsExtra) throws Exception {
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/><Override PartName=\"/word/settings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml\"/></Types>");
        parts.put("_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>");
        parts.put("word/_rels/document.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings\" Target=\"settings.xml\"/></Relationships>");
        parts.put("word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:document " + W + "><w:body>" + body + "</w:body></w:document>");
        parts.put("word/settings.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:settings " + W + ">" + settingsExtra + "<w:trackRevisions/></w:settings>");
        var buf = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(buf)) {
            for (var p : parts.entrySet()) {
                out.putNextEntry(new ZipEntry(p.getKey()));
                out.write(p.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return buf.toByteArray();
    }

    static Map<String, String> entries(byte[] zip) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (var in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        return out;
    }

    @Test void pendingRevisionsAreHiddenInACopyOnly() throws Exception {
        byte[] src = trackedDocx("");
        byte[] before = src.clone();
        var r = DocxFinalView.apply(src);
        assertEquals(2, r.revisions());
        assertArrayEquals(before, src, "the source bytes are never modified");
        var in = entries(src);
        var out = entries(r.bytes());
        assertEquals(in.keySet(), out.keySet());
        assertEquals(in.get("word/document.xml"), out.get("word/document.xml"), "revisions are neither accepted nor dropped");
        String settings = out.get("word/settings.xml");
        assertTrue(settings.contains(DocxFinalView.FINAL_VIEW), settings);
        assertTrue(settings.contains("<w:trackRevisions/>"), settings);
    }

    @Test void existingRevisionViewIsReplacedNotDuplicated() throws Exception {
        var r = DocxFinalView.apply(trackedDocx("<w:revisionView w:insDel=\"1\" w:markup=\"1\"/>"));
        String settings = entries(r.bytes()).get("word/settings.xml");
        assertEquals(1, settings.split("<w:revisionView", -1).length - 1, settings);
        assertTrue(settings.contains(DocxFinalView.FINAL_VIEW), settings);
    }

    @Test void documentsWithoutRevisionsOrNotZipAreLeftAlone() throws Exception {
        byte[] clean = docx("<w:p><w:r><w:t>Clean</w:t></w:r></w:p>", "");
        var r = DocxFinalView.apply(clean);
        assertSame(clean, r.bytes());
        assertEquals(0, r.revisions());
        byte[] junk = "not a zip".getBytes(StandardCharsets.UTF_8);
        assertSame(junk, DocxFinalView.apply(junk).bytes());
    }
}
