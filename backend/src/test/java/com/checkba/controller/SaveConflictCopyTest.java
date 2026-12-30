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

    // ---- Text check: a save that would lose text nobody edited goes to a copy (dev-board#2775) ----

    private static final String CONTRACT = "1. The buyer pays 100.\n2. Delivery within ten days.\n3. Governing law is Singapore.";

    @Test void saveThatLosesUntouchedTextGoesToACopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        // The user changed clause 1; the engine also dropped clause 3, which nobody touched.
        var response = save("1. The buyer pays 200.\n2. Delivery within ten days.", sha(CONTRACT), "editor-a", "1",
                "{\"touched\":[\"1. The buyer pays 200.\"]}");
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertEquals(CONTRACT, read(), "the original is not overwritten");
        assertNull(response.getBody().get("sha256"), "the file did not change, so the editor keeps its base");
        @SuppressWarnings("unchecked") Map<String, Object> textLoss = (Map<String, Object>) response.getBody().get("textLoss");
        assertNotNull(textLoss);
        assertEquals(Boolean.TRUE, textLoss.get("first"));
        @SuppressWarnings("unchecked") Map<String, Object> copy = (Map<String, Object>) textLoss.get("copy");
        assertEquals(5L, copy.get("parentId"));
        assertEquals(1, copies.size());
        assertArrayEquals(doc("1. The buyer pays 200.\n2. Delivery within ten days."), Files.readAllBytes(copies.get(0)));
        @SuppressWarnings("unchecked") List<Map<String, Object>> differences = (List<Map<String, Object>>) textLoss.get("differences");
        assertEquals("body", differences.get(0).get("story"));
        assertTrue(((String) differences.get(0).get("before")).contains("Governing law"), differences.toString());
    }

    @Test void laterSavesOfTheSameSessionGoToTheSameCopy() throws Exception {
        Files.write(document, doc(CONTRACT));
        String base = sha(CONTRACT);
        String edits = "{\"touched\":[\"1. The buyer pays 200.\"]}";
        assertNotNull(save("1. The buyer pays 200.", base, "editor-a", "1", edits).getBody().get("textLoss"));
        var again = save("1. The buyer pays 200.\nNew clause.", base, "editor-a", "2",
                "{\"touched\":[\"1. The buyer pays 200.\",\"New clause.\"]}");
        @SuppressWarnings("unchecked") Map<String, Object> textLoss = (Map<String, Object>) again.getBody().get("textLoss");
        assertEquals(Boolean.FALSE, textLoss.get("first"), "the notice is shown once");
        assertEquals(1, copies.size(), "one copy per opening, not one per autosave");
        assertArrayEquals(doc("1. The buyer pays 200.\nNew clause."), Files.readAllBytes(copies.get(0)), "the copy holds the latest save");
        assertEquals(CONTRACT, read());
    }

    @Test void editsTheSessionReportsAreSavedOverTheFile() throws Exception {
        Files.write(document, doc(CONTRACT));
        String edited = "1. The buyer pays 200.\n3. Governing law is Singapore.";
        var response = save(edited, sha(CONTRACT), "editor-a", "1",
                "{\"touched\":[\"1. The buyer pays 200.\"],\"removed\":[\"2. Delivery within ten days.\"]}");
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody().get("textLoss"));
        assertEquals(sha(edited), response.getBody().get("sha256"));
        assertEquals(edited, read());
        assertTrue(copies.isEmpty());
    }

    @Test void addingTextIsSavedOverTheFile() throws Exception {
        Files.write(document, doc(CONTRACT));
        var response = save(CONTRACT + "\n4. Notices in writing.", sha(CONTRACT), "editor-a", "1", "{\"touched\":[\"4. Notices in writing.\"]}");
        assertNull(response.getBody().get("textLoss"));
        assertEquals(CONTRACT + "\n4. Notices in writing.", read());
    }

    @Test void savesWithoutTheSessionsEditsAreNotTextChecked() throws Exception {
        // Other callers (no textGuard form field) keep today's behaviour.
        Files.write(document, doc(CONTRACT));
        assertEquals(200, save("1. The buyer pays 200.", sha(CONTRACT), "editor-a", "1").getStatusCode().value());
        assertEquals("1. The buyer pays 200.", read());
    }

    @ParameterizedTest @ValueSource(strings = {"xlsx", "pptx"})
    void excelAndPowerPointAreNotTextChecked(String type) throws Exception {
        prepare(type);
        var response = save("other", sha("opened"), "editor-a", "1", "{}");
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody().get("textLoss"));
        assertEquals("other", read());
    }

    @Test void textLossCopyThatCannotBeWrittenSavesNothing() throws Exception {
        when(projectFiles.createFileWithContent(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(byte[].class), any()))
                .thenThrow(new IllegalStateException("disk full"));
        Files.write(document, doc(CONTRACT));
        var response = save("1. The buyer pays 100.", sha(CONTRACT), "editor-a", "1", "{}");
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
        var response = save("PK broken export", sha(CONTRACT), "editor-a", "1", "{}");
        assertNotEquals("TEXT_LOSS_NOT_KEPT", response.getBody().get("reason"));
        assertNull(response.getBody().get("textLoss"));
        assertTrue(copies.isEmpty());
    }

    @Test void diskConflictIsDecidedBeforeTheTextCheck() throws Exception {
        Files.write(document, doc(CONTRACT));
        Files.write(document, doc("from add-in"));
        var response = save("1. The buyer pays 100.", sha(CONTRACT), "editor-a", "1", "{}");
        assertEquals("CONTENT_CHANGED_ON_DISK", response.getBody().get("reason"));
        assertEquals("from add-in", read());
    }

    // ---- Full save of the 0.99.1 cases (random 41 / 45 / 110, sample A): upload -> guard -> copy kept ----
    // Self-made packages with the same structure as the engine's output; the public samples stay out of the repo.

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
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>").getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + WNS + "><w:body>" + body + "</w:body></w:document>")
                    .getBytes(StandardCharsets.UTF_8));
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
        var response = save(saved, sha(opened), "editor-a", "1", "{\"touched\":[\"The buyer pays 200 within ten days.\"]}");
        assertKeptInCopy(opened, saved, response);
    }

    @Test void random45FootnotesNobodyRefersToGoToACopy() throws Exception {
        // footnotes.xml goes from 2 to 6 notes; the body still refers to 2.
        String body = "<w:p>" + wrun("Claim") + noteRef(2) + wrun(" and defence") + noteRef(3) + wrun(".") + "</w:p>";
        String opened = raw("r45-opened", body, notes("Source A.", "Source B."));
        String saved = raw("r45-saved", body + "<w:p>" + wrun("New paragraph.") + "</w:p>",
                notes("Source A.", "Source B.", "Source A.", "Source A.", "Source A.", "Source B."));
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "{\"touched\":[\"New paragraph.\"]}");
        assertKeptInCopy(opened, saved, response);
    }

    @Test void sampleAEditedThenUndoneGoesToACopy() throws Exception {
        // The user edited the paragraph and undid it; the engine wrote the words after the PAGE field into its code.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>%s"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String opened = raw("a-opened", "<w:p>" + wrun("付款安排见 ") + field.formatted("") + wrun(" 页条款目录，以本合同为准。") + "</w:p>", "");
        String saved = raw("a-saved", "<w:p>" + wrun("付款安排见 ") + field.formatted("<w:r><w:instrText>页条款目录</w:instrText></w:r>")
                + wrun("，以本合同为准。") + "</w:p>", "");
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "{\"touched\":[\"付款安排见 1 页条款目录，以本合同为准。\"]}");
        assertKeptInCopy(opened, saved, response);
    }

    @Test void theSameEditsWithoutTheEngineDamageAreSavedOverTheFile() throws Exception {
        // Control for the three cases above: the user's own edits alone are saved normally.
        String opened = raw("ok-opened", "<w:p>" + wrun("The buyer pays 100") + noteRef(2) + wrun(" within ten days.") + "</w:p>", notes("Invoice terms."));
        String saved = raw("ok-saved", "<w:p>" + wrun("The buyer pays 200") + noteRef(2) + wrun(" within ten days.") + "</w:p>", notes("Invoice terms."));
        Files.write(document, doc(opened));
        var response = save(saved, sha(opened), "editor-a", "1", "{\"touched\":[\"The buyer pays 200 within ten days.\"]}");
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getBody().get("textLoss"), String.valueOf(response.getBody()));
        assertEquals(sha(saved), response.getBody().get("sha256"));
        assertEquals(saved, read());
        assertTrue(copies.isEmpty());
    }

    private String sha(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(doc(text)));
    }

    private ResponseEntity<Map<String, Object>> save(String body, String base, String session, String seq) throws Exception {
        return save(body, base, session, seq, null);
    }

    private ResponseEntity<Map<String, Object>> save(String body, String base, String session, String seq, String textGuard) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (textGuard != null) request.setParameter("textGuard", textGuard);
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
