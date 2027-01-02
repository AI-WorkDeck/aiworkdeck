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
    private ProjectFileRepository files;
    private final List<Path> copies = java.util.Collections.synchronizedList(new ArrayList<>());
    private final Map<String, byte[]> docs = new java.util.HashMap<>();
    private String type0;
    private volatile long createDelayMs;

    /** A real Office package of the current type holding this text (OfficeSaveGuard inspects real packages). */
    private byte[] doc(String text) throws Exception {
        if ("txt".equals(type0) || text.startsWith("PK broken")) return text.getBytes(StandardCharsets.UTF_8);
        byte[] cached = docs.get(type0 + ":" + text);
        if (cached != null) return cached;
        var out = new java.io.ByteArrayOutputStream();
        switch (type0) {
            case "docx" -> { try (var d = new org.apache.poi.xwpf.usermodel.XWPFDocument()) {
                for (String line : text.split("\n")) d.createParagraph().createRun().setText(line);
                d.write(out); } }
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
        files = mock(ProjectFileRepository.class);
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
            String key = i.getArgument(0);
            try (java.io.InputStream input = i.getArgument(1)) { Files.write(directory.resolve(key.substring(key.lastIndexOf('/') + 1)), input.readAllBytes()); }
            return key;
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
        // Later builds keep the versioned original before a save; v0.99.0 has no such step. Stubbed by name so this
        // test compiles and runs on both (the fix is picked onto v0.99.0).
        for (var method : WorkSessionService.class.getMethods())
            if (method.getName().equals("recordVersionedOriginalBeforeSave"))
                method.invoke(doReturn(true).when(sessions), anyLong(), anyString(), any());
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
            if (createDelayMs > 0) Thread.sleep(createDelayMs);
            // ConflictPolicy.RENAME, as the real service: a taken name gets a number, nothing is overwritten.
            String asked = i.getArgument(2), free = asked;
            for (int n = 1; Files.exists(directory.resolve(free)); n++) free = asked.replace(".", " (" + n + ").");
            Path copy = directory.resolve(free);
            Files.write(copy, (byte[]) i.getArgument(6));
            copies.add(copy);
            ProjectFile row = new ProjectFile();
            row.setId(90L + copies.size()); row.setProjectId(7L); row.setParentId(i.getArgument(1));
            row.setName(free); row.setFileType(i.getArgument(3));
            row.setFilePath("projects/7/" + free);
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

    @Test void twoConcurrentRefusalsOfTheSameSaveMakeOneCopy() throws Exception {
        // A duplicated request: both refusals reach keepAsCopy before either has recorded its copy.
        createDelayMs = 800;
        Files.write(document, doc("from add-in"));
        String opened = sha("opened");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<ResponseEntity<Map<String, Object>>> one = () -> { start.await(); return save("editor edits", opened, "editor-a", "1"); };
            var a = pool.submit(one);
            var b = pool.submit(one);
            start.countDown();
            var ra = a.get(30, java.util.concurrent.TimeUnit.SECONDS);
            var rb = b.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(409, ra.getStatusCode().value());
            assertEquals(409, rb.getStatusCode().value());
            assertEquals(1, copies.size(), "one copy, not \"(my changes)\" and \"(my changes) (2)\": " + copies);
            assertEquals(((Map<?, ?>) ra.getBody().get("copy")).get("fileId"), ((Map<?, ?>) rb.getBody().get("copy")).get("fileId"));
        } finally { pool.shutdownNow(); }
        assertEquals("from add-in", read());
    }

    @Test void anIncompleteChunkedSaveDoesNotAnswerWithABase() throws Exception {
        // The first chunk of a larger upload: its hash is not the file's, so it must not become the next base.
        // Office files only take complete exports (OFFICE_COMPLETE_EXPORT_REQUIRED), so chunks are a non-Office path.
        file.setFileType("bin");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/octet-stream"); request.setContent(doc("one"));
        request.setParameter("saveSession", "editor-a"); request.setParameter("saveSeq", "1");
        request.setParameter("baseSha256", sha("opened"));
        request.addHeader("X-File-Total-Size", String.valueOf(doc("one").length + 1000));
        ResponseEntity<Map<String, Object>> response;
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            response = controller.uploadFile("11", null, 0L, "session", null, request);
        }
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertNull(response.getBody().get("sha256"));
        // And a complete one does.
        assertEquals(sha("two"), save("two", sha("one"), "editor-a", "2").getBody().get("sha256"));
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

    // ---- Text baseline: what POST /text-baseline answered when the editor opened the file (dev-board#2775) ----
    // clean: saves are written without a text check; lossy: every save goes to one copy; none (missing, unknown,
    // or the check failed): the save is compared with the file and any difference goes to a copy; unchecked: as before.

    private static final String CONTRACT = "1. The buyer pays 100.\n2. Delivery within ten days.\n3. Governing law is Singapore.";
    private static final String EDITED = "1. The buyer pays 200.\n2. Delivery within ten days.";

    @Test void noneSendsASaveThatLosesTextToACopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        // The user changed clause 1; the engine also dropped clause 3.
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "none", sha(CONTRACT));
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertEquals(CONTRACT, read(), "the original is not overwritten");
        assertNull(response.getBody().get("sha256"), "the file did not change, so the editor keeps its base");
        @SuppressWarnings("unchecked") Map<String, Object> textLoss = (Map<String, Object>) response.getBody().get("textLoss");
        assertNotNull(textLoss);
        assertEquals(Boolean.TRUE, textLoss.get("first"));
        @SuppressWarnings("unchecked") Map<String, Object> copy = (Map<String, Object>) textLoss.get("copy");
        assertEquals(5L, copy.get("parentId"));
        assertEquals(1, copies.size());
        assertArrayEquals(doc(EDITED), Files.readAllBytes(copies.get(0)));
        @SuppressWarnings("unchecked") List<Map<String, Object>> differences = (List<Map<String, Object>>) textLoss.get("differences");
        assertEquals("body", differences.get(0).get("story"));
        assertEquals("text", differences.get(0).get("kind"));
    }

    @Test void noneSendsASaveWithoutTheMailMergeSettingsToACopy() throws Exception {
        try (var d = new org.apache.poi.xwpf.usermodel.XWPFDocument(new java.io.ByteArrayInputStream(doc(CONTRACT))); var out = new java.io.ByteArrayOutputStream()) {
            d.getSettings().setUpdateFields();      // makes POI write the part
            d.write(out);
            var merged = new java.io.ByteArrayOutputStream();
            try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(out.toByteArray())); var zip = new java.util.zip.ZipOutputStream(merged)) {
                for (java.util.zip.ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                    byte[] part = in.readAllBytes();
                    if (entry.getName().equals("word/settings.xml")) part = new String(part, StandardCharsets.UTF_8).replaceFirst("(<(\\w+):settings[^>]*>)", "$1<$2:mailMerge/>").getBytes(StandardCharsets.UTF_8);
                    zip.write(part);
                }
            }
            docs.put("docx:letters", merged.toByteArray());
        }
        Files.write(document, doc("letters"));
        var response = save(CONTRACT, sha("letters"), "editor-a", "1", "none", null);
        assertEquals("letters", read(), "the original is not overwritten");
        assertArrayEquals(doc(CONTRACT), Files.readAllBytes(copies.get(0)));
        assertTrue(String.valueOf(response.getBody().get("textLoss")).contains("mailMerge"), String.valueOf(response.getBody()));
        // lost words do not hide it: the editor goes by the kinds listed
        response = save(EDITED, sha("letters"), "editor-b", "1", "none", null);
        @SuppressWarnings("unchecked") var both = (List<Map<String, Object>>) ((Map<String, Object>) response.getBody().get("textLoss")).get("differences");
        assertEquals("mailMerge", both.get(0).get("kind"));
        assertEquals("text", both.get(1).get("kind"), both.toString());
        assertTrue(both.size() <= 3, both.toString());
    }

    @Test void noneSendsTheUsersOwnEditsToACopyToo() throws Exception {
        // Without a baseline nothing tells the user's edits from the engine's: any difference is kept aside.
        Files.write(document, doc(CONTRACT));
        var response = save(CONTRACT + "\n4. Notices in writing.", sha(CONTRACT), "editor-a", "1", "none", null);
        assertNotNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(CONTRACT, read());
    }

    @Test void noneWritesASaveThatChangesNothing() throws Exception {
        Files.write(document, doc(CONTRACT));
        var response = save(CONTRACT, sha(CONTRACT), "editor-a", "1", "none", null);
        assertNull(response.getBody().get("textLoss"));
        assertEquals(sha(CONTRACT), response.getBody().get("sha256"));
        assertTrue(copies.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"", "missing", "bogus"})
    void aMissingOrUnknownBaselineIsNone(String mode) throws Exception {
        Files.write(document, doc(CONTRACT));
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "missing".equals(mode) ? null : mode, sha(CONTRACT));
        assertNotNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(CONTRACT, read());
        assertEquals(1, copies.size());
    }

    @Test void cleanWritesWithoutATextCheck() throws Exception {
        Files.write(document, doc(CONTRACT));
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "clean", sha(CONTRACT));
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(sha(EDITED), response.getBody().get("sha256"));
        assertEquals(EDITED, read());
        assertTrue(copies.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"clean", "unchecked", "none"})
    void aSaveWhoseTitleWordCannotFindGoesToACopy(String baseline) throws Exception {
        Files.write(document, doc(CONTRACT));
        String standard = "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties";
        docs.put("docx:" + EDITED, withCoreLink(doc(CONTRACT), standard));
        assertNull(save(EDITED, sha(CONTRACT), "editor-a", "1", baseline, sha(CONTRACT)).getBody().get("textLoss"), "the standard link is written");
        Files.write(document, doc(CONTRACT));
        docs.put("docx:" + EDITED, withCoreLink(doc(CONTRACT), standard.replace("package/2006", "officedocument/2006")));
        var response = save(EDITED, sha(CONTRACT), "editor-b", "1", baseline, sha(CONTRACT));
        assertNotNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertArrayEquals(doc(CONTRACT), Files.readAllBytes(document), "the file keeps its title");
        assertEquals(1, copies.size());
    }

    private static byte[] withCoreLink(byte[] docx, String type) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(docx)); var zip = new java.util.zip.ZipOutputStream(out)) {
            for (java.util.zip.ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                byte[] part = in.readAllBytes();
                if (entry.getName().equals("_rels/.rels")) part = new String(part, StandardCharsets.UTF_8)
                        .replaceAll("http://[^\"]*/metadata/core-properties", type).getBytes(StandardCharsets.UTF_8);
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                zip.write(part);
            }
        }
        return out.toByteArray();
    }

    @Test void cleanStaysCleanOverTheEditorsOwnSaves() throws Exception {
        // baselineSha stays the bytes the editor opened; the base moves on with each of its saves.
        Files.write(document, doc(CONTRACT));
        String baseline = sha(CONTRACT);
        assertEquals(sha("one"), save("one", baseline, "editor-a", "1", "clean", baseline).getBody().get("sha256"));
        assertEquals(sha("two"), save("two", sha("one"), "editor-a", "2", "clean", baseline).getBody().get("sha256"));
        // The answer to save 2 was lost: the editor still sends base "one"; the disk is its own last save.
        assertEquals(sha("three"), save("three", sha("one"), "editor-a", "3", "clean", baseline).getBody().get("sha256"));
        assertEquals("three", read());
        assertTrue(copies.isEmpty());
    }

    @Test void cleanStillHoldsAfterTheBackendRestarts() throws Exception {
        // The verdict lives in the editor, not in the backend: a restart forgets the session's saves, not the baseline.
        Files.write(document, doc(CONTRACT));
        String baseline = sha(CONTRACT);
        assertEquals(sha("one"), save("one", baseline, "editor-a", "1", "clean", baseline).getBody().get("sha256"));
        ReflectionTestUtils.setField(content, "conflicts", newGuard());
        var response = save("two", sha("one"), "editor-a", "2", "clean", baseline);
        assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals("two", read());
        assertTrue(copies.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "not-a-sha"})
    void cleanWithoutAValidBaselineShaIsNone(String baselineSha) throws Exception {
        Files.write(document, doc(CONTRACT));
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "clean", "missing".equals(baselineSha) ? null : baselineSha);
        assertNotNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(CONTRACT, read());
    }

    @Test void cleanOverAFileChangedOnDiskIsAConflictNotAWrite() throws Exception {
        Files.write(document, doc(CONTRACT));
        Files.write(document, doc("from add-in"));
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "clean", sha(CONTRACT));
        assertEquals(409, response.getStatusCode().value());
        assertEquals("CONTENT_CHANGED_ON_DISK", response.getBody().get("reason"));
        assertEquals("from add-in", read());
    }

    @Test void lossySendsEverySaveOfTheSessionToOneCopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        String base = sha(CONTRACT);
        var first = save(CONTRACT + "\nNew clause.", base, "editor-a", "1", "lossy", base);
        @SuppressWarnings("unchecked") Map<String, Object> textLoss = (Map<String, Object>) first.getBody().get("textLoss");
        assertNotNull(textLoss, String.valueOf(first.getBody()));
        assertEquals(Boolean.TRUE, textLoss.get("first"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> differences = (List<Map<String, Object>>) textLoss.get("differences");
        assertEquals(1, differences.size(), "never an empty list: the editor would say it differs in 0 places");
        assertEquals("open", differences.get(0).get("story"), "the loss is the opening itself; the editor names its kinds");
        assertEquals("open", differences.get(0).get("kind"));
        var again = save(CONTRACT + "\nNew clause.\nAnother.", base, "editor-a", "2", "lossy", base);
        @SuppressWarnings("unchecked") Map<String, Object> second = (Map<String, Object>) again.getBody().get("textLoss");
        assertEquals(Boolean.FALSE, second.get("first"), "the notice is shown once");
        assertEquals(1, copies.size(), "one copy per opening, not one per autosave");
        assertArrayEquals(doc(CONTRACT + "\nNew clause.\nAnother."), Files.readAllBytes(copies.get(0)), "the copy holds the latest save");
        assertEquals(CONTRACT, read(), "the original is untouched");
    }

    // The copy is overwritten only while it holds what this editor last wrote there and nothing else has it open.

    @SuppressWarnings("unchecked")
    private Map<String, Object> lossy(String body, String session, String seq, String editSession) throws Exception {
        MockHttpServletRequest request = request(body, sha(CONTRACT), session, seq);
        request.setParameter("textBaseline", "lossy");
        request.setParameter("baselineSha", sha(CONTRACT));
        request.setParameter("editSession", editSession);
        request.setParameter("editGen", seq);
        var response = upload(request);
        assertEquals(CONTRACT, read(), "the original is untouched");
        return (Map<String, Object>) response.getBody().get("textLoss");
    }

    private static Object copyName(Map<String, Object> textLoss) { return ((Map<?, ?>) textLoss.get("copy")).get("name"); }

    @Test void everyAutosaveOfOneOpeningGoesToTheSameCopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        for (int n = 1; n <= 12; n++) {
            var kept = lossy(CONTRACT + "\nTyped " + n, "editor-a", String.valueOf(n), "load-1");
            assertEquals(n == 1, kept.get("first"));
            assertNull(kept.get("previous"));
            assertArrayEquals(doc(CONTRACT + "\nTyped " + n), Files.readAllBytes(copies.get(0)));
        }
        assertEquals(1, copies.size());
    }

    @Test void aCopyChangedElsewhereIsLeftAloneAndTheSaveGoesToANewOne() throws Exception {
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        Files.write(copies.get(0), doc("edited in another tab or in Word"));

        var kept = lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1");
        assertEquals(2, copies.size());
        assertArrayEquals(doc("edited in another tab or in Word"), Files.readAllBytes(copies.get(0)), "their edits stay");
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(1)));
        assertEquals(Boolean.TRUE, kept.get("first"), "the editor must name the new copy");
        assertEquals(copies.get(0).getFileName().toString(), kept.get("previous"), "and say which one was left alone");
        assertEquals(copies.get(1).getFileName().toString(), copyName(kept));

        // From here on the new copy is the one that is kept up to date.
        var next = lossy(CONTRACT + "\nOne two three", "editor-a", "3", "load-1");
        assertEquals(Boolean.FALSE, next.get("first"));
        assertNull(next.get("previous"));
        assertEquals(2, copies.size());
        assertArrayEquals(doc(CONTRACT + "\nOne two three"), Files.readAllBytes(copies.get(1)));
    }

    @Test void theCopysOwnTabAndTheOriginalsTabBothKeepTheirText() throws Exception {
        // The copy is open in a second tab, which loaded it before the original's next autosave.
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        String loadedByCopyTab = sha(CONTRACT + "\nOne");
        lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1");
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(0)), "not saved by its own tab yet: still ours");

        // The second tab now saves over newer content: refused, and kept next to it.
        ProjectFile row = projectFiles.findFile(91L).orElseThrow();
        row.setFileType("docx"); row.setUserId(3L);
        when(files.findById(91L)).thenReturn(Optional.of(row));
        MockHttpServletRequest request = request(CONTRACT + "\nOne edited in the copy", loadedByCopyTab, "editor-b", "1");
        var refused = upload("91", request);
        assertEquals("CONTENT_CHANGED_ON_DISK", refused.getBody().get("reason"), String.valueOf(refused.getBody()));
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(0)));
        assertArrayEquals(doc(CONTRACT + "\nOne edited in the copy"), Files.readAllBytes(copies.get(1)));
    }

    @ParameterizedTest @ValueSource(strings = {"~$", "~$-1", "~$-2", ".~", ".~lock"})
    void aCopyOpenInWordWpsOrLibreOfficeIsNotOverwritten(String marker) throws Exception {
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        String name = copies.get(0).getFileName().toString();
        Files.writeString(directory.resolve(switch (marker) {
            case "~$-1" -> "~$" + name.substring(1);
            case "~$-2" -> "~$" + name.substring(2);
            case ".~lock" -> ".~lock." + name + "#";
            default -> marker + name;
        }), "open");

        var kept = lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1");
        assertArrayEquals(doc(CONTRACT + "\nOne"), Files.readAllBytes(copies.get(0)));
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(1)));
        assertEquals(name, kept.get("previous"));
        lossy(CONTRACT + "\nOne two three", "editor-a", "3", "load-1");
        assertEquals(2, copies.size(), "not one more copy per autosave while Word stays open");
    }

    @Test void aCopyHeldByAnotherProgramGoesToANewOne() throws Exception {
        // Windows: replacing the file throws while Word has it open.
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        String held = copies.get(0).getFileName().toString();
        doThrow(new com.checkba.storage.StorageException("in use")).when(storage).save(endsWith("/" + held), any());
        var kept = lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1");
        assertArrayEquals(doc(CONTRACT + "\nOne"), Files.readAllBytes(copies.get(0)));
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(1)));
        assertEquals(held, kept.get("previous"));
    }

    @Test void aCopyThatWasDeletedIsMadeAgain() throws Exception {
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        Files.delete(copies.get(0));
        var kept = lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1");
        assertEquals(Boolean.TRUE, kept.get("first"));
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(1)));
    }

    @Test void theEditorLoadingTheFileAgainDoesNotOverwriteTheEarlierCopy() throws Exception {
        // Same tab, same save session, but the engine restarted or reloaded: it holds the original again.
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nAn hour of work", "editor-a", "1", "load-1");
        var kept = lossy(CONTRACT + "\nx", "editor-a", "2", "load-2");
        assertEquals(Boolean.TRUE, kept.get("first"));
        assertArrayEquals(doc(CONTRACT + "\nAn hour of work"), Files.readAllBytes(copies.get(0)));
        assertArrayEquals(doc(CONTRACT + "\nx"), Files.readAllBytes(copies.get(1)));
    }

    @Test void afterARestartOpeningTheOriginalAgainDoesNotOverwriteTheEarlierCopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nBefore the restart", "editor-a", "1", "load-1");
        ReflectionTestUtils.setField(content, "conflicts", newGuard());
        lossy(CONTRACT + "\nAfter the restart", "editor-b", "1", "load-1");
        assertArrayEquals(doc(CONTRACT + "\nBefore the restart"), Files.readAllBytes(copies.get(0)));
        assertArrayEquals(doc(CONTRACT + "\nAfter the restart"), Files.readAllBytes(copies.get(1)));
    }

    @Test void anOlderSaveArrivingLateDoesNotOverwriteANewerOneInTheCopy() throws Exception {
        // Save 2 is past the file's own check and waits for the copy while save 3 (sent after a timeout) lands first.
        Files.write(document, doc(CONTRACT));
        lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1");
        var waiting = new java.util.concurrent.atomic.AtomicBoolean(true);
        // The copy is looked up between the file's own check and the write.
        doAnswer(i -> {
            if (waiting.getAndSet(false)) ReflectionTestUtils.invokeMethod(content, "recordAppliedSave", 11L,
                    new ProjectFileContentService.SaveOrder("editor-a", 3L, "load-1", 3L));
            ProjectFile row = new ProjectFile();
            row.setId(91L); row.setProjectId(7L); row.setName(copies.get(0).getFileName().toString());
            row.setFilePath("projects/7/" + row.getName());
            return Optional.of(row);
        }).when(projectFiles).findFile(91L);
        assertNull(lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1"), "refused as STALE_SAVE");
        assertArrayEquals(doc(CONTRACT + "\nOne"), Files.readAllBytes(copies.get(0)));
        assertEquals(1, copies.size());
    }

    @Test void twoOverlappingFirstSavesMakeOneCopy() throws Exception {
        createDelayMs = 500;
        Files.write(document, doc(CONTRACT));
        doc(CONTRACT + "\nOne"); doc(CONTRACT + "\nOne two");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> lossy(CONTRACT + "\nOne", "editor-a", "1", "load-1"));
            Thread.sleep(150);
            var b = pool.submit(() -> lossy(CONTRACT + "\nOne two", "editor-a", "2", "load-1"));
            a.get(30, java.util.concurrent.TimeUnit.SECONDS); b.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertEquals(1, copies.size());
        assertArrayEquals(doc(CONTRACT + "\nOne two"), Files.readAllBytes(copies.get(0)));
    }

    @Test void uncheckedKeepsTodaysBehaviour() throws Exception {
        // The baseline could not read the file (encrypted, not a package it understands): saved as before.
        Files.write(document, doc(CONTRACT));
        var response = save(EDITED, sha(CONTRACT), "editor-a", "1", "unchecked", null);
        assertNull(response.getBody().get("textLoss"));
        assertEquals(EDITED, read());
    }

    // dev-board#3186: the project has version history and the opened file is already committed there (prepare stubs
    // recordVersionedOriginalBeforeSave to true), so until now no original was kept. A save the open-time check could not
    // judge is written over the file; "恢复原件" must bring back the bytes as opened, also after a second save.
    @Test void uncheckedFirstSaveKeepsTheOpenedFileForRestoreEvenWithVersionHistory() throws Exception {
        Files.write(document, doc(CONTRACT));
        assertNull(save(EDITED, sha(CONTRACT), "editor-a", "1", "unchecked", sha(CONTRACT)).getBody().get("textLoss"));
        assertEquals(EDITED, read());
        String second = EDITED + "\n4. Second save.";
        assertNull(save(second, sha(EDITED), "editor-a", "2", "unchecked", sha(CONTRACT)).getBody().get("textLoss"));
        assertEquals(second, read());
        var state = content.originalState(11, 7, 3L);
        assertNotNull(state.original(), "the opened bytes are kept");
        assertEquals(sha(CONTRACT), state.original().sha256(), "the kept original is the file as opened, not a save's output");
        content.restoreOriginal(11, 7, 3L, state.currentSha256());
        assertArrayEquals(doc(CONTRACT), Files.readAllBytes(document), "restore brings back the bytes as opened");
    }

    @Test void anOriginalKeptByAnEarlierSessionIsNotReplacedByALaterUncheckedSave() throws Exception {
        // Session A kept the file as opened; session B opens A's output and saves it unchecked. The kept original stays A's.
        Files.write(document, doc(CONTRACT));
        save(EDITED, sha(CONTRACT), "editor-a", "1", "unchecked", sha(CONTRACT));
        String later = EDITED + "\n5. Later session.";
        assertNull(save(later, sha(EDITED), "editor-b", "1", "unchecked", sha(EDITED)).getBody().get("textLoss"));
        assertEquals(later, read());
        var state = content.originalState(11, 7, 3L);
        assertEquals(sha(CONTRACT), state.original().sha256(), "the earlier session's original wins");
        content.restoreOriginal(11, 7, 3L, state.currentSha256());
        assertArrayEquals(doc(CONTRACT), Files.readAllBytes(document));
    }

    @Test void aCheckedFirstSaveWithVersionHistoryStillKeepsNoExtraOriginal() throws Exception {
        // Only UNCHECKED adds the kept original; a clean save relies on the version history as before.
        Files.write(document, doc(CONTRACT));
        save(EDITED, sha(CONTRACT), "editor-a", "1", "clean", sha(CONTRACT));
        assertEquals(EDITED, read());
        assertNull(content.originalState(11, 7, 3L).original());
    }

    @Test void theBaselineAlsoComesInHeaders() throws Exception {
        Files.write(document, doc(CONTRACT));
        MockHttpServletRequest request = request(CONTRACT + "\nNew clause.", sha(CONTRACT), "editor-a", "1");
        request.addHeader("X-AWD-Text-Baseline", "lossy");
        request.addHeader("X-AWD-Baseline-Sha", sha(CONTRACT));
        assertNotNull(upload(request).getBody().get("textLoss"));
        assertEquals(CONTRACT, read());

        MockHttpServletRequest clean = request(EDITED, sha(CONTRACT), "editor-b", "1");
        clean.addHeader("X-AWD-Text-Baseline", "clean");
        clean.addHeader("X-AWD-Baseline-Sha", sha(CONTRACT));
        assertEquals(sha(EDITED), upload(clean).getBody().get("sha256"));
        assertEquals(EDITED, read());
    }

    @Test void uploadsWithoutABaseAreNotTextChecked() throws Exception {
        // Other callers (no baseSha256) keep today's behaviour, whatever they send.
        Files.write(document, doc(CONTRACT));
        assertEquals(200, save(EDITED, null, "editor-a", "1", "lossy", null).getStatusCode().value());
        assertEquals(EDITED, read());
        assertTrue(copies.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"xlsx", "pptx"})
    void excelAndPowerPointAreNotTextChecked(String type) throws Exception {
        prepare(type);
        for (String mode : new String[]{"none", "lossy"}) {
            var response = save("other " + mode, sha(read()), "editor-" + mode, "1", mode, null);
            assertEquals(200, response.getStatusCode().value());
            assertNull(response.getBody().get("textLoss"));
            assertEquals("other " + mode, read());
        }
    }

    @Test void textLossCopyThatCannotBeWrittenSavesNothing() throws Exception {
        when(projectFiles.createFileWithContent(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(byte[].class), any()))
                .thenThrow(new IllegalStateException("disk full"));
        Files.write(document, doc(CONTRACT));
        var response = save("1. The buyer pays 100.", sha(CONTRACT), "editor-a", "1", "none", null);
        assertEquals(409, response.getStatusCode().value());
        assertEquals("TEXT_LOSS_NOT_KEPT", response.getBody().get("reason"));
        assertEquals("not_started", response.getBody().get("writeState"));
        assertNotNull(response.getBody().get("differences"));
        assertEquals(CONTRACT, read());
    }

    @Test void aFileTheGuardCannotReadIsNotJudgedHere() throws Exception {
        // Whether a save can be opened is the editor's XML check (#2732); this guard only compares text it can read.
        Files.write(document, doc(CONTRACT));
        // (Later builds refuse it earlier in OfficeSaveGuard, 422; v0.99.0 has no such step and writes it, 200.)
        var response = save("PK broken export", sha(CONTRACT), "editor-a", "1", "none", null);
        assertNotEquals("TEXT_LOSS_NOT_KEPT", response.getBody().get("reason"));
        assertNull(response.getBody().get("textLoss"));
        assertTrue(copies.isEmpty());
    }

    @Test void diskConflictIsDecidedBeforeTheTextCheck() throws Exception {
        Files.write(document, doc(CONTRACT));
        Files.write(document, doc("from add-in"));
        var response = save("1. The buyer pays 100.", sha(CONTRACT), "editor-a", "1", "none", null);
        assertEquals("CONTENT_CHANGED_ON_DISK", response.getBody().get("reason"));
        assertEquals("from add-in", read());
    }

    // ---- Full save of the 0.99.1 cases (random 41 / 45 / 110, sample A): upload -> guard -> copy kept ----
    // Self-made packages with the same structure as the engine's output; the public samples stay out of the repo.
    // Saved without a baseline answer ("none"): each goes to a copy. The baseline endpoint test checks the same damage alone.

    private static final String WNS = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";

    private static String wrun(String text) { return "<w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r>"; }

    private static String noteRef(int id) { return "<w:r><w:footnoteReference w:id=\"" + id + "\"/></w:r>"; }

    private static String notes(String... texts) {
        StringBuilder out = new StringBuilder("<w:footnote w:id=\"-1\" w:type=\"separator\"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>"
                + "<w:footnote w:id=\"0\" w:type=\"continuationSeparator\"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote>");
        for (int i = 0; i < texts.length; i++) out.append("<w:footnote w:id=\"").append(i + 2).append("\"><w:p>").append(wrun(texts[i])).append("</w:p></w:footnote>");
        return out.toString();
    }

    /** Registers a hand-built .docx under {@code name}, so {@code save(name, ...)} and {@code sha(name)} use it. */
    private String raw(String name, String body, String footnotes) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("[Content_Types].xml"));
            zip.write(("<?xml version=\"1.0\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>").getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + WNS + "><w:body>" + body + "</w:body></w:document>")
                    .getBytes(StandardCharsets.UTF_8));
            // Package relationships, so the Office package check that runs after the text check can open it.
            zip.putNextEntry(new java.util.zip.ZipEntry("_rels/.rels"));
            zip.write(("<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                    + "</Relationships>").getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new java.util.zip.ZipEntry("word/_rels/document.xml.rels"));
            zip.write(("<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + (footnotes.isEmpty() ? "" : "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/footnotes\" Target=\"footnotes.xml\"/>")
                    + "</Relationships>").getBytes(StandardCharsets.UTF_8));
            if (!footnotes.isEmpty()) {
                zip.putNextEntry(new java.util.zip.ZipEntry("word/footnotes.xml"));
                zip.write(("<?xml version=\"1.0\"?><w:footnotes " + WNS + ">" + footnotes + "</w:footnotes>").getBytes(StandardCharsets.UTF_8));
            }
        }
        docs.put("docx:" + name, out.toByteArray());
        return name;
    }

    /** The save went to a copy: the file is unchanged, the editor keeps its base, the copy holds the saved bytes. */
    private void assertKeptInCopy(String opened, String saved, ResponseEntity<Map<String, Object>> response) throws Exception {
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody().get("textLoss"), "the save is reported as a text loss: " + response.getBody());
        assertNull(response.getBody().get("sha256"), "the file did not change, so the editor stays unsaved on its base");
        assertEquals(opened, read(), "the original is not overwritten");
        assertEquals(1, copies.size());
        assertArrayEquals(doc(saved), Files.readAllBytes(copies.get(0)), "the copy holds exactly what the editor saved");
    }

    @Test void random41And110TheSameFootnoteTwiceGoesToACopy() throws Exception {
        // The user typed in the clause; the engine also repeated its footnote.
        String opened = raw("r41-opened", "<w:p>" + wrun("The buyer pays 100") + noteRef(2) + wrun(" within ten days.") + "</w:p>", notes("Invoice terms."));
        String saved = raw("r41-saved", "<w:p>" + wrun("The buyer pays 200") + noteRef(2) + wrun(" within ten days.") + noteRef(3) + "</w:p>",
                notes("Invoice terms.", "Invoice terms."));
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "none", null);
        assertKeptInCopy(opened, saved, response);
    }

    @Test void random45FootnotesNobodyRefersToGoToACopy() throws Exception {
        // footnotes.xml goes from 2 to 6 notes; the body still refers to 2.
        String body = "<w:p>" + wrun("Claim") + noteRef(2) + wrun(" and defence") + noteRef(3) + wrun(".") + "</w:p>";
        String opened = raw("r45-opened", body, notes("Source A.", "Source B."));
        String saved = raw("r45-saved", body + "<w:p>" + wrun("New paragraph.") + "</w:p>",
                notes("Source A.", "Source B.", "Source A.", "Source A.", "Source A.", "Source B."));
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "none", null);
        assertKeptInCopy(opened, saved, response);
    }

    /**
     * dev-board#3197. With a clean baseline the change is the user's own: written. A formula taken out is not called lost
     * text either; the older count of a file's contents still asks about it, as it does for a picture.
     */
    @Test void aWordLostInAFormulaGoesToACopyAndAFormulaTheUserChangedDoesNot() throws Exception {
        String formula = "<w:p><m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:r><m:t>%s</m:t></m:r></m:oMath></w:p>";
        String opened = raw("formula-opened", formula.formatted("sum=x"), ""), saved = raw("formula-saved", formula.formatted("x"), "");
        String without = raw("formula-removed", "<w:p>" + wrun("No formula.") + "</w:p>", "");
        Files.write(document, doc(opened));
        assertKeptInCopy(opened, saved, save(saved, sha(opened), "editor-a", "1", "none", null));
        assertNull(save(saved, sha(opened), "editor-a", "2").getBody().get("textLoss"), "the user's own change");
        assertEquals(saved, read());
        var removed = save(without, sha(saved), "editor-a", "3");
        assertNull(removed.getBody().get("textLoss"), "the user took it out");
        assertEquals("OFFICE_CONTENT_LOSS", removed.getBody().get("reason"));
    }

    @Test void sampleAEditedThenUndoneGoesToACopy() throws Exception {
        // The user edited the paragraph and undid it; the engine wrote the words after the PAGE field into its code.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>%s"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String opened = raw("a-opened", "<w:p>" + wrun("付款安排见 ") + field.formatted("") + wrun(" 页条款目录，以本合同为准。") + "</w:p>", "");
        String saved = raw("a-saved", "<w:p>" + wrun("付款安排见 ") + field.formatted("<w:r><w:instrText>页条款目录</w:instrText></w:r>")
                + wrun("，以本合同为准。") + "</w:p>", "");
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "none", null);
        assertKeptInCopy(opened, saved, response);
    }

    @Test void theSameEditsWithoutTheEngineDamageAreSavedOverTheFile() throws Exception {
        // Control for the three cases above: with a clean baseline the user's own edits are saved normally.
        String opened = raw("ok-opened", "<w:p>" + wrun("The buyer pays 100") + noteRef(2) + wrun(" within ten days.") + "</w:p>", notes("Invoice terms."));
        String saved = raw("ok-saved", "<w:p>" + wrun("The buyer pays 200") + noteRef(2) + wrun(" within ten days.") + "</w:p>", notes("Invoice terms."));
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "clean", sha(opened));
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(sha(saved), response.getBody().get("sha256"));
        assertEquals(saved, read());
        assertTrue(copies.isEmpty());
    }

    // ---- Sections (dev-board#2775): the words are the same, the pages are not ----

    private static final String TURNED = "<w:p>" + wrun("Terms") + "</w:p><w:p><w:pPr><w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr></w:pPr></w:p><w:p>" + wrun("Table") + "</w:p>"
            + "<w:sectPr><w:type w:val=\"%s\"/><w:pgSz w:w=\"%s\" w:h=\"%s\"/></w:sectPr>";

    @Test void noneSendsASaveThatChangesTheSectionsToACopy() throws Exception {
        String opened = raw("s-opened", TURNED.formatted("nextPage", 16838, 11906), ""), saved = raw("s-saved", TURNED.formatted("nextPage", 11906, 16838), "");
        Files.write(document, doc(opened));
        assertKeptInCopy(opened, saved, save(saved, sha(opened), "editor-a", "1", "none", null));
    }

    @Test void noneWritesAnOddPageStartThatBecameTheNextPage() throws Exception {
        String opened = raw("o-opened", TURNED.formatted("oddPage", 16838, 11906), ""), saved = raw("o-saved", TURNED.formatted("nextPage", 16838, 11906), "");
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "none", null);
        assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(saved, read());
    }

    @Test void sectionsTheUserAddedTurnedOrDeletedAreSavedOverTheFile() throws Exception {
        String opened = raw("u-opened", TURNED.formatted("nextPage", 16838, 11906), "");
        String turned = raw("u-turned", TURNED.formatted("continuous", 11906, 16838), "");
        String joined = raw("u-joined", "<w:p>" + wrun("Terms") + "</w:p><w:p>" + wrun("Table") + "</w:p><w:sectPr><w:pgSz w:w=\"16838\" w:h=\"11906\"/></w:sectPr>", "");
        Files.write(document, doc(opened));
        String base = opened;
        int seq = 0;
        for (String saved : List.of(turned, joined, opened)) {
            var response = save(saved, sha(base), "editor-a", String.valueOf(++seq), "clean", sha(opened));
            assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
            assertEquals(saved, read());
            base = saved;
        }
        assertTrue(copies.isEmpty());
    }

    private String sha(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(doc(text)));
    }

    /** A save from an editor whose baseline came out clean on the bytes it opened (here: its base). */
    private ResponseEntity<Map<String, Object>> save(String body, String base, String session, String seq) throws Exception {
        return save(body, base, session, seq, "clean", base);
    }

    /** textBaseline / baselineSha null = not sent. */
    private ResponseEntity<Map<String, Object>> save(String body, String base, String session, String seq,
                                                     String textBaseline, String baselineSha) throws Exception {
        MockHttpServletRequest request = request(body, base, session, seq);
        if (textBaseline != null) request.setParameter("textBaseline", textBaseline);
        if (baselineSha != null) request.setParameter("baselineSha", baselineSha);
        return upload(request);
    }

    private MockHttpServletRequest request(String body, String base, String session, String seq) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/octet-stream"); request.setContent(doc(body));
        request.setParameter("mustExist", "1");
        if (session != null) request.setParameter("saveSession", session);
        if (seq != null) request.setParameter("saveSeq", seq);
        if (base != null) request.setParameter("baseSha256", base);
        return request;
    }

    private ResponseEntity<Map<String, Object>> upload(MockHttpServletRequest request) { return upload("11", request); }

    private ResponseEntity<Map<String, Object>> upload(String fileId, MockHttpServletRequest request) {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            return controller.uploadFile(fileId, null, null, "session", null, request);
        }
    }

    /** A fresh guard, as after a backend restart (the guard keeps the session's last saves in memory only). */
    private static Object newGuard() throws Exception {
        var constructor = Class.forName("com.checkba.service.SaveConflictGuard").getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }
}
