// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileContentService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#2775: the Office/WPS add-in replaced the file on disk while the desktop editor had it open,
 * and the editor's next save silently overwrote it. The editor now sends the SHA-256 of the bytes it
 * loaded (or last saved) as {@code baseSha256}; a save over different bytes writes nothing to the file
 * and lands the editor's bytes in a copy next to it. Real disk bytes and the real content service.
 */
class SaveConflictCopyTest {
    @TempDir Path directory;
    private FileController controller;
    private ProjectFileContentService content;
    private StorageService storage;
    private ProjectFileService projectFiles;
    private Path document;
    private ProjectFile file;
    private final List<Path> copies = new ArrayList<>();
    private final Map<String, byte[]> docs = new java.util.HashMap<>();
    private String type0;

    /** A real Office package of the current type holding this text (OfficeSaveGuard inspects real packages). */
    private byte[] doc(String text) throws Exception {
        if ("txt".equals(type0)) return text.getBytes(StandardCharsets.UTF_8);
        byte[] cached = docs.get(type0 + ":" + text);
        if (cached != null) return cached;
        var out = new java.io.ByteArrayOutputStream();
        switch (type0) {
            case "docx" -> { try (var d = new org.apache.poi.xwpf.usermodel.XWPFDocument()) { d.createParagraph().createRun().setText(text); d.write(out); } }
            case "xlsx" -> { try (var w = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) { w.createSheet("S").createRow(0).createCell(0).setCellValue(text); w.write(out); } }
            case "pptx" -> { try (var p = new org.apache.poi.xslf.usermodel.XMLSlideShow()) { p.createSlide().createTextBox().setText(text); p.write(out); } }
            default -> throw new IllegalArgumentException(type0);
        }
        docs.put(type0 + ":" + text, out.toByteArray());
        return out.toByteArray();
    }

    private String read() throws Exception {
        byte[] bytes = Files.readAllBytes(document);
        for (var entry : docs.entrySet()) if (java.util.Arrays.equals(entry.getValue(), bytes)) return entry.getKey().substring(entry.getKey().indexOf(':') + 1);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void prepare(String type) throws Exception {
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        file = new ProjectFile();
        file.setId(11L); file.setUid("file-uid"); file.setProjectId(7L); file.setUserId(3L); file.setParentId(5L);
        file.setName("contract." + type); file.setFileType(type); file.setFilePath("projects/7/contract." + type);
        when(files.findById(11L)).thenReturn(Optional.of(file));
        when(files.save(any())).thenAnswer(i -> i.getArgument(0));
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        storage = mock(StorageService.class);
        when(factory.getStorageService()).thenReturn(storage);
        document = directory.resolve("contract." + type);
        type0 = type;
        Files.write(document, doc("opened"));
        when(storage.exists(anyString())).thenAnswer(i -> Files.exists(document));
        when(storage.getSize(anyString())).thenAnswer(i -> Files.size(document));
        when(storage.save(anyString(), any())).thenAnswer(i -> {
            try (java.io.InputStream input = i.getArgument(1)) { Files.write(document, input.readAllBytes()); }
            return i.getArgument(0);
        });
        when(storage.load(anyString())).thenAnswer(i -> new org.springframework.core.io.FileSystemResource(document));
        var roots = mock(ProjectStorageResolver.class);
        when(roots.hasLocalRootForVersionLock(anyLong())).thenReturn(true);
        when(roots.projectRoot(anyLong())).thenAnswer(i -> directory.resolve("project-" + i.getArgument(0)));
        when(roots.resolve(anyString())).thenAnswer(i -> {
            String key = i.getArgument(0);
            return directory.resolve(key.substring(key.lastIndexOf('/') + 1));
        });
        when(roots.globalRoot()).thenReturn(directory.resolve("global"));
        WorkSessionService sessions = spy(new WorkSessionService(new ProjectRepoService(roots), mock(ProjectTreeManifestService.class),
                mock(WorkSessionRepository.class), mock(TaskScheduler.class), files, event -> {}));
        doNothing().when(sessions).onChangeSignal(anyLong(), any(), any());
        doReturn(true).when(sessions).recordVersionedOriginalBeforeSave(anyLong(), anyString(), any());
        controller = new FileController();
        ReflectionTestUtils.setField(controller, "projectFileRepository", files);
        ReflectionTestUtils.setField(controller, "projectMemberService", members);
        ReflectionTestUtils.setField(controller, "fileAccess", mock(ProjectFileAccessService.class));
        ReflectionTestUtils.setField(controller, "storageResolver", mock(ProjectStorageResolver.class));
        ReflectionTestUtils.setField(controller, "storageServiceFactory", factory);
        ReflectionTestUtils.setField(controller, "workSessionService", sessions);
        ReflectionTestUtils.setField(controller, "taskExecutor", (java.util.concurrent.Executor) command -> {});
        content = com.checkba.service.ContentServiceTestSupport.create(files, factory, members,
                mock(ProjectFileAccessService.class), roots, sessions);
        ReflectionTestUtils.setField(controller, "contentService", content);
        projectFiles = mock(ProjectFileService.class);
        when(projectFiles.createFileWithContent(anyLong(), any(), anyString(), anyString(), anyLong(),
                eq(ProjectFileService.ConflictPolicy.RENAME), any(byte[].class), any())).thenAnswer(i -> {
            Path copy = directory.resolve((String) i.getArgument(2));
            Files.write(copy, (byte[]) i.getArgument(6));
            copies.add(copy);
            ProjectFile row = new ProjectFile();
            row.setId(90L + copies.size()); row.setProjectId(7L); row.setParentId(i.getArgument(1));
            row.setName(i.getArgument(2)); row.setFileType(i.getArgument(3));
            row.setFilePath("projects/7/" + i.getArgument(2));
            return row;
        });
        when(projectFiles.findFile(anyLong())).thenAnswer(i -> {
            for (Path copy : copies) {
                long id = 91L + copies.indexOf(copy);
                if (id != (Long) i.getArgument(0)) continue;
                ProjectFile row = new ProjectFile();
                row.setId(id); row.setProjectId(7L); row.setName(copy.getFileName().toString());
                row.setFilePath("projects/7/" + copy.getFileName());
                return Optional.of(row);
            }
            return Optional.empty();
        });
        content.setProjectFileService(projectFiles);
    }

    @BeforeEach void defaults() throws Exception { prepare("docx"); }

    // Spec 1 and 3, for Word, Excel and PowerPoint: the new content on disk stays, the editor's goes to a copy.
    @ParameterizedTest @ValueSource(strings = {"docx", "xlsx", "pptx"})
    void saveOverContentChangedOnDiskKeepsBothVersions(String type) throws Exception {
        prepare(type);
        String opened = sha("opened");
        Files.write(document, doc("from add-in")); // DocumentMirrorWriter.replace: no event, no version

        var response = save("editor edits", opened, "editor-a", "1");

        assertEquals(409, response.getStatusCode().value());
        assertEquals("CONTENT_CHANGED_ON_DISK", response.getBody().get("reason"));
        assertEquals("not_started", response.getBody().get("writeState"));
        assertEquals(sha("from add-in"), response.getBody().get("currentSha256"));
        assertEquals("from add-in", read(), "the add-in's content must not be overwritten");
        @SuppressWarnings("unchecked") Map<String, Object> copy = (Map<String, Object>) response.getBody().get("copy");
        assertNotNull(copy, "the editor's content is kept in a copy");
        assertEquals(1, copies.size());
        assertArrayEquals(doc("editor edits"), Files.readAllBytes(copies.get(0)));
        String name = (String) copy.get("name");
        assertTrue(name.startsWith("contract") && name.endsWith("." + type), name);
        assertNotEquals(file.getName(), name);
        assertEquals(5L, copy.get("parentId"), "next to the original");
        assertEquals(sha("editor edits"), copy.get("sha256"));
        assertNotNull(copy.get("fileId"));
        assertTrue(((String) response.getBody().get("message")).length() > 0);
        verify(projectFiles).createFileWithContent(eq(7L), eq(5L), eq(name), eq(type), eq(3L),
                eq(ProjectFileService.ConflictPolicy.RENAME), any(byte[].class), any());
    }

    @Test void retryOfTheSameConflictingSaveDoesNotMakeASecondCopy() throws Exception {
        Files.write(document, doc("from add-in"));
        var first = save("editor edits", sha("opened"), "editor-a", "1");
        var again = save("editor edits", sha("opened"), "editor-a", "1");
        assertEquals(409, again.getStatusCode().value());
        assertEquals(1, copies.size());
        assertEquals(((Map<?, ?>) first.getBody().get("copy")).get("fileId"), ((Map<?, ?>) again.getBody().get("copy")).get("fileId"));
    }

    @Test void copyThatCannotBeWrittenStillWritesNothingToTheFile() throws Exception {
        when(projectFiles.createFileWithContent(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(byte[].class), any()))
                .thenThrow(new IllegalStateException("disk full"));
        Files.write(document, doc("from add-in"));
        var response = save("editor edits", sha("opened"), "editor-a", "1");
        assertEquals(409, response.getStatusCode().value());
        assertEquals("CONTENT_CHANGED_ON_DISK", response.getBody().get("reason"));
        assertEquals("not_started", response.getBody().get("writeState"));
        assertNull(response.getBody().get("copy"), "no copy: the editor keeps its unsaved changes");
        assertEquals("from add-in", read());
    }

    // Spec 5: no false positives.
    @Test void editorsOwnConsecutiveSavesPass() throws Exception {
        assertEquals(200, save("one", sha("opened"), "editor-a", "1").getStatusCode().value());
        var two = save("two", sha("one"), "editor-a", "2");
        assertEquals(200, two.getStatusCode().value());
        assertEquals(sha("two"), two.getBody().get("sha256"), "the save answers with the new base");
        assertEquals(200, save("three", sha("two"), "editor-a", "3").getStatusCode().value());
        assertEquals("three", read());
        assertTrue(copies.isEmpty());
    }

    @Test void editorsOwnSaveWhoseAnswerWasLostStillPasses() throws Exception {
        // The answer to save 1 never arrived, so the editor still holds the base it opened with.
        assertEquals(200, save("one", sha("opened"), "editor-a", "1").getStatusCode().value());
        assertEquals(200, save("two", sha("opened"), "editor-a", "2").getStatusCode().value());
        assertEquals("two", read());
        assertTrue(copies.isEmpty());
    }

    @Test void anotherEditorsSaveIsNotTakenForOurOwn() throws Exception {
        assertEquals(200, save("one", sha("opened"), "editor-a", "1").getStatusCode().value());
        assertEquals(409, save("mine", sha("opened"), "editor-b", "1").getStatusCode().value());
        assertEquals("one", read());
    }

    @Test void restoringAnOldVersionThenReloadingPasses() throws Exception {
        assertEquals(200, save("draft 2", sha("opened"), "editor-a", "1").getStatusCode().value());
        // Version restore writes the old bytes, then reloadFromBackend downloads them: the base is their hash.
        Files.write(document, doc("draft 1"));
        assertEquals(200, save("draft 1 edited", sha("draft 1"), "editor-a", "2").getStatusCode().value());
        assertEquals("draft 1 edited", read());
        assertTrue(copies.isEmpty());
    }

    @Test void aiEditingTheFileThenReloadingPasses() throws Exception {
        prepare("txt");
        // AI direct write through the shared content path (text_* tools use mutateText), then the editor reloads.
        content.mutateText(11L, 7L, 3L, f -> {}, true, before -> before + " + AI", 1 << 20);
        assertEquals("opened + AI", read());
        assertEquals(200, save("opened + AI + typed", sha("opened + AI"), "editor-a", "1").getStatusCode().value());
        assertTrue(copies.isEmpty());
    }

    @Test void aiEditsMadeThroughTheEditorAreOrdinaryOwnSaves() throws Exception {
        // doc_* edits run inside the editor; the disk only changes through the editor's own saves.
        assertEquals(200, save("AI edit 1", sha("opened"), "editor-a", "1").getStatusCode().value());
        assertEquals(200, save("AI edit 2", sha("AI edit 1"), "editor-a", "2").getStatusCode().value());
        assertTrue(copies.isEmpty());
    }

    @Test void identicalBytesAreNotAConflict() throws Exception {
        Files.write(document, doc("same"));
        assertEquals(200, save("same", sha("opened"), "editor-a", "1").getStatusCode().value());
        assertTrue(copies.isEmpty());
    }

    @Test void uploadsWithoutABaseKeepTheExistingBehavior() throws Exception {
        Files.write(document, doc("from add-in"));
        assertEquals(200, save("legacy", null, "editor-a", "1").getStatusCode().value());
        assertEquals("legacy", read());
        assertEquals(200, save("bad base", "not-a-hash", "editor-a", "2").getStatusCode().value());
        assertTrue(copies.isEmpty());
    }

    @Test void conflictIsDecidedBeforeTheStaleSaveRecordOrAnyVersionWork() throws Exception {
        Files.write(document, doc("from add-in"));
        assertEquals(409, save("stale", sha("opened"), "editor-a", "5").getStatusCode().value());
        // The rejected save recorded nothing: a later save of the reloaded content with a lower seq still lands.
        assertEquals(200, save("reloaded + typed", sha("from add-in"), "editor-a", "1").getStatusCode().value());
    }

    private String sha(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(doc(text)));
    }

    private ResponseEntity<Map<String, Object>> save(String body, String base, String session, String seq) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/octet-stream"); request.setContent(doc(body));
        request.setParameter("mustExist", "1");
        if (session != null) request.setParameter("saveSession", session);
        if (seq != null) request.setParameter("saveSeq", seq);
        if (base != null) request.setParameter("baseSha256", base);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            return controller.uploadFile("11", null, null, "session", null, request);
        }
    }
}
