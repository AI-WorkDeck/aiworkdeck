// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2460：清洁稿只从本项目的 .docx 生成，只放进本项目的文件夹，源文件不动。 */
class ProjectFileCleanCopyServiceTest {

    private ProjectFileService files;
    private ProjectFileRepository repo;
    private ProjectFileAccessService access;
    private StorageService storage;
    private ProjectFileCleanCopyService service;

    private static ProjectFile file(long id, long projectId, String name, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(projectId);
        f.setName(name);
        f.setIsFolder(folder);
        f.setIsDeleted(false);
        f.setFilePath("p/" + id);
        return f;
    }

    @BeforeEach
    void setUp() throws Exception {
        files = mock(ProjectFileService.class);
        repo = mock(ProjectFileRepository.class);
        access = mock(ProjectFileAccessService.class);
        storage = mock(StorageService.class);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        service = new ProjectFileCleanCopyService(files, repo, access, factory);
        when(files.getFile(9L)).thenReturn(file(9, 1, "NDA-我方修订v1.docx", false));
        when(files.getFile(50L)).thenReturn(file(50, 1, "对外", true));
        when(files.getFileBytes(9L)).thenReturn(DocxFinalViewTest.trackedDocx(""));
        when(files.generateWpsFileId(1L)).thenReturn("w");
        when(files.createFile(eq(1L), eq(50L), eq("NDA-清洁稿.docx"), eq("docx"), anyLong(), isNull(), eq("w"), eq(7L),
                eq(ProjectFileService.ConflictPolicy.RENAME))).thenReturn(file(60, 1, "NDA-清洁稿.docx", false));
    }

    @Test void writesTheCleanBytesIntoTheTargetFolder() throws Exception {
        var copy = service.create(1L, 9L, 50L, "NDA-清洁稿.docx", 7L);
        assertEquals(60L, copy.file().getId());
        assertEquals(2, copy.revisions());
        verify(access).requireRead(any(), eq(7L));
        ArgumentCaptor<InputStream> saved = ArgumentCaptor.forClass(InputStream.class);
        verify(storage).save(eq("p/60"), saved.capture());
        String xml = DocxFinalViewTest.entries(saved.getValue().readAllBytes()).get("word/document.xml");
        assertFalse(xml.contains("DELETEDWORD"));
    }

    @Test void refusesOtherProjectsFoldersAndNonWordFiles() {
        when(files.getFile(51L)).thenReturn(file(51, 2, "对外", true));
        when(files.getFile(52L)).thenReturn(file(52, 1, "a.docx", false));
        when(files.getFile(10L)).thenReturn(file(10, 1, "a.pdf", false));
        assertThrows(IllegalArgumentException.class, () -> service.create(1L, 9L, 51L, "x.docx", 7L), "folder in another project");
        assertThrows(IllegalArgumentException.class, () -> service.create(1L, 9L, 52L, "x.docx", 7L), "target is not a folder");
        assertThrows(IllegalArgumentException.class, () -> service.create(2L, 9L, null, "x.docx", 7L), "source in another project");
        assertThrows(IllegalArgumentException.class, () -> service.create(1L, 10L, 50L, "x.docx", 7L), "not a .docx");
        assertThrows(IllegalArgumentException.class, () -> service.create(1L, 9L, 50L, "../x.docx", 7L), "path in the name");
        verifyNoInteractions(storage);
    }

    @Test void theCleanCopyKeepsTheAigcRecord() throws Exception { // dev-board#3049
        when(files.getFileBytes(9L)).thenReturn(com.checkba.service.aigc.AigcTestLabels.marked(DocxFinalViewTest.trackedDocx(""), "docx", "0123456789abcdef0123456789abcdef"));
        service.create(1L, 9L, 50L, "NDA-清洁稿.docx", 7L);
        ArgumentCaptor<InputStream> saved = ArgumentCaptor.forClass(InputStream.class);
        verify(storage).save(eq("p/60"), saved.capture());
        assertEquals("0123456789abcdef0123456789abcdef", com.checkba.service.aigc.AigcTestLabels.numberIn(saved.getValue().readAllBytes(), "docx"));
    }
}
