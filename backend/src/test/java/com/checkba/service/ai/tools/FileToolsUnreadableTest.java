// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.exception.TikaException;
import org.junit.jupiter.api.Test;

/**
 * D32 (robustness-20 r14): a corrupt docx made extract_file_text return the raw parser exception
 * ("TIKA-198: Illegal IOException from ...PackageParser"); the model quoted it to the lawyer and kept
 * trying other tools. Parser failures now map to a plain, final message.
 */
class FileToolsUnreadableTest {

    @Test
    void corruptPackageBecomesAPlainFinalMessage() {
        // the shape ProjectFileTextExtractor actually throws: IOException wrapping a TikaException
        IOException e = new IOException("TIKA-198: Illegal IOException from org.apache.tika.parser.pkg.PackageParser@1",
                new TikaException("TIKA-198: Illegal IOException from org.apache.tika.parser.pkg.PackageParser@1"));
        String msg = FileTools.unreadableFileMessage(e);
        assertNotNull(msg);
        assertEquals(AttachmentMessages.error("fileUnreadable"), msg);
        assertFalse(msg.contains("TIKA"), msg);
        assertFalse(msg.contains("Exception"), msg);
    }

    @Test
    void zipDamageIsUnreadableToo() {
        assertEquals(AttachmentMessages.error("fileUnreadable"),
                FileTools.unreadableFileMessage(new IOException("x", new java.util.zip.ZipException("invalid LOC header"))));
    }

    @Test
    void passwordProtectedFilesSaySo() {
        IOException e = new IOException("enc", new EncryptedDocumentException("Unable to process: document is encrypted"));
        assertEquals(AttachmentMessages.error("fileEncrypted"), FileTools.unreadableFileMessage(e));
    }

    @Test
    void otherFailuresAreNotRelabelled() {
        // storage / permission problems are not "the file is damaged"
        assertNull(FileTools.unreadableFileMessage(new IOException("No space left on device")));
        assertNull(FileTools.unreadableFileMessage(new SecurityException("denied")));
    }

    // ---------------------------------------------------------------- review 16: the read record is typed, not read off the text

    private static com.checkba.model.entity.ProjectFile file(long id) {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(id);
        f.setProjectId(7L);
        f.setName("f" + id + ".docx");
        f.setFileType("docx");
        f.setIsFolder(false);
        return f;
    }

    private static FileTools toolsWith(com.checkba.model.entity.ProjectFile f, com.checkba.service.file.ProjectFileTextExtractor extractor) {
        com.checkba.repository.ProjectFileRepository repo = org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        org.mockito.Mockito.when(repo.findById(f.getId())).thenReturn(java.util.Optional.of(f));
        return new FileTools(org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class), repo, null, null, null, null, null, null, extractor);
    }

    private static void inRun(String conv, Runnable body) {
        com.checkba.service.ai.FileReadLedger.arm(conv);
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId("7");
        ToolContextHolder.set(new ToolContext(7L, conv, 1L, null, java.util.List.of(), java.util.Set.of(), null, java.util.Set.of(), null, null, null));
        try { body.run(); } finally { ToolContextHolder.clear(); com.checkba.service.ai.context.ProjectContextHolder.clear(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"zh-TW", "ja-JP", "de-DE", "zh-CN", "en-US"})
    @org.junit.jupiter.api.DisplayName("复审 16 R16-1：加密 / 读不开的文件在任何界面语言下都记成「未能读取」，不看回执文字")
    void anUnreadableFileIsRecordedAsFailedInEveryLanguage(String lang) throws Exception {
        com.checkba.model.entity.ProjectFile f = file(31L);
        com.checkba.service.file.ProjectFileTextExtractor extractor = org.mockito.Mockito.mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        org.mockito.Mockito.when(extractor.extractText(f)).thenThrow(new IOException("enc", new EncryptedDocumentException("encrypted")));
        FileTools tools = toolsWith(f, extractor);
        String conv = "conv-r161-" + lang;
        com.checkba.service.AppLanguageScope.run(lang, () -> inRun(conv, () -> tools.extract_file_text(31L, null, null)));
        com.checkba.service.ai.FileReadLedger.Reads reads = com.checkba.service.ai.FileReadLedger.of(conv);
        assertEquals(java.util.Set.of(31L), reads.failed(), lang);
        assertTrue(reads.read().isEmpty(), lang);
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("复审 16 R16-3：超过单次上限的文件记为只读了一部分，除非这次运行分页读到了文末")
    void aFileLongerThanOneReadIsPartialUntilTheRunReadsToItsEnd() throws Exception {
        com.checkba.model.entity.ProjectFile f = file(32L);
        com.checkba.service.file.ProjectFileTextExtractor extractor = org.mockito.Mockito.mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        org.mockito.Mockito.when(extractor.extractText(f)).thenReturn("字".repeat(ToolFileGuard.MAX_TOOL_TEXT_CHARS + 20_000));
        FileTools tools = toolsWith(f, extractor);
        inRun("conv-r163", () -> tools.extract_file_text(32L, null, null));
        com.checkba.service.ai.FileReadLedger.Reads first = com.checkba.service.ai.FileReadLedger.of("conv-r163");
        assertEquals(java.util.Set.of(32L), first.read());
        assertEquals(java.util.Set.of(32L), first.partial(), "cut at the per-read limit: partial");
        inRun("conv-r163", () -> tools.extract_file_text(32L, ToolFileGuard.MAX_TOOL_TEXT_CHARS, null));
        assertTrue(com.checkba.service.ai.FileReadLedger.of("conv-r163").partial().isEmpty(), "paged to its end: read in full");
    }
}
