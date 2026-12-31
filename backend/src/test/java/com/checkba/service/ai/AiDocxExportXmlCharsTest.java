// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.aigc.AigcTestLabels;
import com.checkba.util.style.StyleProfiles;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PDF 抽出来的文字里常带 XML 1.0 不允许的控制字符（如 U+0002，字体私有编码的残留）。
 * docx4j 不替你挡：原样写进 word/document.xml，产出的 docx 编辑器打不开、预览也渲染不出
 * （dev-board#1016/#1018 的直接原因）。落盘前必须剔除，且 \t \n \r 保留。
 */
class AiDocxExportXmlCharsTest {

    private static AiDocxExportService service(AtomicReference<byte[]> saved) throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        ProjectFile pf = new ProjectFile();
        pf.setId(11L);
        pf.setName("out.docx");
        pf.setFilePath("projects/3/out.docx");
        when(files.createFileWithContent(eq(3L), any(), anyString(), anyString(), anyLong(),
                eq(ProjectFileService.ConflictPolicy.RENAME), any(byte[].class), any(), anyString())).thenAnswer(inv -> {
            saved.set(inv.getArgument(6, byte[].class));
            return pf;
        });
        return new AiDocxExportService(files, mock(ProjectRagService.class),
                mock(StyleProfileResolver.class));
    }

    /** 解出 word/document.xml 并用标准 XML 解析器读一遍：非法字符在这里抛 SAXParseException。 */
    private static String parseDocumentXml(byte[] docx) throws Exception {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(docx))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if ("word/document.xml".equals(e.getName())) {
                    byte[] xml = zip.readAllBytes();
                    DocumentBuilderFactory.newInstance().newDocumentBuilder()
                            .parse(new ByteArrayInputStream(xml));
                    return new String(xml, java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("docx 里没有 word/document.xml");
    }

    @Test
    @DisplayName("markdown 里带 U+0002 等控制字符：导出的 document.xml 仍是合法 XML，正文照常保留")
    void controlCharsAreStrippedBeforeSave() throws Exception {
        AtomicReference<byte[]> saved = new AtomicReference<>();
        String md = "# 标题\u0002\n\n第一条\u0001 甲方\u0008应当\u000B支付\t价款\u001F。";
        service(saved).exportMarkdownToDocx(3L, null, 1L, "out.docx", md, StyleProfiles.houseDefault());

        assertNotNull(saved.get(), "没有落盘");
        String xml = assertDoesNotThrow(() -> parseDocumentXml(saved.get()),
                "document.xml 不是合法 XML，编辑器打不开这份 docx");
        assertTrue(xml.contains("甲方"), xml);
        assertTrue(xml.contains("支付"), xml);
    }

    @Test
    @DisplayName("overwriteMarkdownDocx：整篇重渲染后的字节交给 overwriteBinaryContent 覆盖原文件（不新建行），正文是新内容")
    void overwriteRendersIntoTheExistingFile() throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        ProjectFile pf = new ProjectFile();
        pf.setId(11L);
        pf.setFilePath("projects/3/out.docx");
        AtomicReference<byte[]> saved = new AtomicReference<>();
        when(files.overwriteBinaryContent(eq(3L), eq(11L), any(byte[].class), eq(1L))).thenAnswer(inv -> {
            saved.set(inv.getArgument(2, byte[].class));
            return pf;
        });
        AiDocxExportService svc = new AiDocxExportService(files,
                mock(ProjectRagService.class), mock(StyleProfileResolver.class));

        svc.overwriteMarkdownDocx(3L, 11L, 1L, "| 合同 | 违约金 |\n|---|---|\n| 华北 | 万分之五\u0002 |",
                StyleProfiles.houseDefault());

        assertNotNull(saved.get(), "没有覆盖");
        String xml = parseDocumentXml(saved.get());
        assertTrue(xml.contains("万分之五"), xml);
        verify(files, never()).createFile(anyLong(), any(), anyString(), anyString(), any(), any(), anyString(),
                anyLong(), any());
    }

    @Test
    @DisplayName("stripXmlInvalidChars：剔除 C0 控制字符、孤立代理与 U+FFFE/U+FFFF，保留 \\t \\n \\r 与正常增补字符")
    void stripperKeepsWhitespaceAndSupplementary() {
        String in = "a\u0000b\u0002c\td\ne\rf\u000Bg￾h￿i\uD800j😀k";
        assertEquals("abc\td\ne\rfghij😀k", AiDocxExportService.stripXmlInvalidChars(in));
        assertEquals("", AiDocxExportService.stripXmlInvalidChars(""));
        assertEquals(null, AiDocxExportService.stripXmlInvalidChars(null));
        String clean = "普通正文，无需改动。";
        assertTrue(clean == AiDocxExportService.stripXmlInvalidChars(clean), "干净文本应原样返回同一实例");
    }

    @Test
    @DisplayName("dev-board#3062：导出的回答文首有「AI生成内容」，申请不加时没有；隐藏标识两种情况都在")
    void anExportedAnswerStartsWithTheVisibleLabel(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        AtomicReference<byte[]> saved = new AtomicReference<>();
        AiDocxExportService service = service(saved);
        service.setAigcLabelsForTest(AigcTestLabels.mainland(dir, true));
        for (boolean visible : new boolean[]{true, false}) {
            service.exportAnswerToDocx(3L, null, 1L, "out.docx", "# 回答\n\n正文", "conv-9", true, visible);
            assertEquals(visible, com.checkba.service.aigc.AigcVisibleMark.onDocx(saved.get()));
            assertEquals(visible, parseDocumentXml(saved.get()).contains("AI生成内容"));
            assertEquals(visible, AigcTestLabels.entryOf(saved.get(), "docx", dir, "export-answer").visible());
        }
    }

    @Test
    @DisplayName("dev-board#3049：AI 写的 Word 带 AIGC 标识；转换来的文字不带；对话回答只有平台生成的才带")
    void onlyWhatTheAiWroteCarriesTheAigcRecord(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        AtomicReference<byte[]> saved = new AtomicReference<>();
        AiDocxExportService service = service(saved);
        service.setAigcLabelsForTest(AigcTestLabels.mainland(dir, true));

        service.exportMarkdownToDocx(3L, null, 1L, "out.docx", "# 甲", StyleProfiles.houseDefault());
        AigcTestLabels.entryOf(saved.get(), "docx", dir, "write-docx");

        service.exportMarkdownToDocx(3L, null, 1L, "out.docx", "# 识别出来的文字");
        assertNull(AigcTestLabels.record(saved.get(), "docx"), "converted text is not the AI's");

        service.exportAnswerToDocx(3L, null, 1L, "out.docx", "回答", "conv-9");
        assertEquals("conv-9", AigcTestLabels.entryOf(saved.get(), "docx", dir, "export-answer").conversationId());
        service.exportAnswerToDocx(3L, null, 1L, "out.docx", "回答", null);
        assertNull(AigcTestLabels.record(saved.get(), "docx"));
    }

    @Test
    @DisplayName("dev-board#3049：整篇重写沿用原编号；原来没有标识的，按这次生成新盖")
    void rewritingAWholeDocumentKeepsItsNumber(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        AtomicReference<byte[]> saved = new AtomicReference<>();
        when(files.overwriteBinaryContent(anyLong(), anyLong(), any(byte[].class), any())).thenAnswer(inv -> {
            saved.set(inv.getArgument(2, byte[].class));
            ProjectFile pf = new ProjectFile(); pf.setId(11L); pf.setFilePath("p/x.docx"); return pf;
        });
        AiDocxExportService service = new AiDocxExportService(files, mock(ProjectRagService.class), mock(StyleProfileResolver.class));
        service.setAigcLabelsForTest(AigcTestLabels.mainland(dir, true));
        String id = "0123456789abcdef0123456789abcdef";
        when(files.getFileBytes(11L)).thenReturn(AigcTestLabels.marked("docx", id), AigcTestLabels.sample("docx"));

        service.overwriteMarkdownDocx(3L, 11L, 1L, "# 新稿", StyleProfiles.houseDefault());
        assertEquals(id, AigcTestLabels.numberIn(saved.get(), "docx"));
        service.overwriteMarkdownDocx(3L, 11L, 1L, "# 新稿", StyleProfiles.houseDefault());
        AigcTestLabels.entryOf(saved.get(), "docx", dir, "write-docx");
    }

    @Test
    @DisplayName("dev-board#3049：交办草稿在后台写，编号仍能对回那位用户的那次对话")
    void anAssignmentDraftLeadsBackToItsRun(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        ProjectFileService files = mock(ProjectFileService.class);
        AtomicReference<byte[]> saved = new AtomicReference<>();
        ProjectFile pf = new ProjectFile(); pf.setId(11L); pf.setFilePath("p/x.docx");
        when(files.createFileWithContent(any(), any(), any(), any(), any(), any(), any(byte[].class), any()))
                .thenAnswer(inv -> { saved.set(inv.getArgument(6, byte[].class)); return pf; });
        when(files.overwriteBinaryContent(anyLong(), anyLong(), any(byte[].class), any()))
                .thenAnswer(inv -> { saved.set(inv.getArgument(2, byte[].class)); return pf; });
        when(files.getFileBytes(11L)).thenReturn(AigcTestLabels.sample("docx"));
        AiDocxExportService service = new AiDocxExportService(files, mock(ProjectRagService.class), mock(StyleProfileResolver.class));
        service.setAigcLabelsForTest(AigcTestLabels.mainland(dir, true));

        service.exportMarkdownToDocxComplete(3L, null, 1L, "a.docx", "# 草稿", "{}", 7L, "run-1");
        var made = AigcTestLabels.entryOf(saved.get(), "docx", dir, "assignment");
        assertEquals("run-1", made.conversationId());
        assertEquals(7L, made.userId());
        service.overwriteMarkdownDocx(3L, 11L, 1L, "# 草稿", 7L, "run-2");
        assertEquals("run-2", AigcTestLabels.entryOf(saved.get(), "docx", dir, "assignment").conversationId());
    }
}
