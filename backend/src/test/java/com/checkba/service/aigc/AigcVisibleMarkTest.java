// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import org.junit.jupiter.api.DisplayName;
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

/** The label a reader sees in an exported Word file (dev-board#3062). */
class AigcVisibleMarkTest {

    static Map<String, byte[]> parts(byte[] file) throws Exception {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) parts.put(e.getName(), in.readAllBytes());
        }
        return parts;
    }

    static String firstLine(byte[] docx) throws Exception {
        var content = WordprocessingMLPackage.load(new ByteArrayInputStream(docx)).getMainDocumentPart().getContent();
        return org.docx4j.TextUtils.getText(content.get(0));
    }

    private static byte[] docx(String documentXml) throws Exception {
        return with(AigcTestLabels.sample("docx"), "word/document.xml", documentXml);
    }

    static byte[] with(byte[] file, String name, String xml) throws Exception {
        Map<String, byte[]> parts = parts(file);
        parts.put(name, xml.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                zip.write(part.getValue());
            }
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("文首单独一段；其余部件一字节不动；再加一次不会变成两行")
    void theLabelIsTheFirstParagraphAndNothingElseChanges() throws Exception {
        byte[] plain = AigcTestLabels.sample("docx");
        assertFalse(AigcVisibleMark.onDocx(plain));
        byte[] shown = AigcVisibleMark.docx(plain);
        assertEquals("AI生成内容", firstLine(shown));
        assertTrue(AigcVisibleMark.onDocx(shown));
        assertSame(shown, AigcVisibleMark.docx(shown));

        Map<String, byte[]> before = parts(plain), after = parts(shown);
        assertEquals(before.keySet(), after.keySet());
        before.forEach((name, data) -> {
            if (!name.equals("word/document.xml")) assertArrayEquals(data, after.get(name), name);
        });
        String xml = new String(after.get("word/document.xml"), StandardCharsets.UTF_8);
        String old = new String(before.get("word/document.xml"), StandardCharsets.UTF_8);
        assertEquals(old.split("<w:p[ >]").length + 1, xml.split("<w:p[ >]").length, "one paragraph more");
    }

    @Test
    @DisplayName("提到这几个字的正文不算标识；用别的前缀写的文档也能加")
    void aSentenceWithTheseWordsIsNotTheLabel() throws Exception {
        String ns = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
        byte[] mention = docx("<w:document xmlns:w=\"" + ns + "\"><w:body><w:p><w:r><w:t>AI生成内容的规定</w:t></w:r></w:p></w:body></w:document>");
        assertFalse(AigcVisibleMark.onDocx(mention));
        assertEquals("AI生成内容", firstLine(AigcVisibleMark.docx(mention)));

        byte[] other = AigcVisibleMark.docx(docx("<x:document xmlns:x=\"" + ns + "\"><x:body><x:p><x:r><x:t>正文</x:t></x:r></x:p></x:body></x:document>"));
        assertEquals("AI生成内容", firstLine(other));
    }

    @Test
    @DisplayName("加不上就原样返回，不影响导出")
    void aFileThatCannotTakeItComesBackAsItWas() throws Exception {
        for (byte[] file : new byte[][]{"not a zip".getBytes(StandardCharsets.UTF_8), AigcTestLabels.sample("xlsx"), docx("<broken"), docx("<a/>")}) {
            assertSame(file, AigcVisibleMark.docx(file));
            assertFalse(AigcVisibleMark.onDocx(file));
        }
    }
}
