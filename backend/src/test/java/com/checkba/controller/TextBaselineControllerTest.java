// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#2775: POST /api/files/{id}/text-baseline. The editor opens a .docx, saves it unedited and sends that
 * back: would its saves lose anything the file has? The answer (clean / lossy / unchecked) goes with each save.
 */
class TextBaselineControllerTest {
    private static final String W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";

    @TempDir Path directory;
    private FileController controller;
    private ProjectMemberService members;
    private ProjectFileAccessService access;
    private ProjectFile file;
    private Path document;

    @BeforeEach void prepare() throws Exception {
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        file = new ProjectFile();
        file.setId(11L); file.setProjectId(7L); file.setUserId(3L); file.setParentId(5L);
        file.setName("contract.docx"); file.setFileType("docx"); file.setFilePath("projects/7/contract.docx");
        when(files.findById(11L)).thenReturn(Optional.of(file));
        members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        access = mock(ProjectFileAccessService.class);
        var roots = mock(ProjectStorageResolver.class);
        document = directory.resolve("contract.docx");
        when(roots.resolve(anyString())).thenAnswer(i -> {
            String key = i.getArgument(0);
            return directory.resolve(key.substring(key.lastIndexOf('/') + 1));
        });
        controller = new FileController();
        ReflectionTestUtils.setField(controller, "projectFileRepository", files);
        ReflectionTestUtils.setField(controller, "projectMemberService", members);
        ReflectionTestUtils.setField(controller, "fileAccess", access);
        ReflectionTestUtils.setField(controller, "storageResolver", roots);
    }

    @Test void aFileThatSurvivesTheEditorIsClean() throws Exception {
        byte[] opened = docx(p("1. The buyer pays 100.") + p("2. Delivery within ten days."), "");
        Files.write(document, opened);
        var response = check(opened, sha(opened));
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertEquals(0, response.getBody().get("code"));
        assertEquals("clean", response.getBody().get("verdict"));
        assertEquals(List.of(), response.getBody().get("kinds"));
        assertEquals(List.of(), response.getBody().get("examples"));
        String copyName = (String) response.getBody().get("copyName");
        assertTrue(copyName.startsWith("contract (") && copyName.endsWith(").docx"), copyName);
        assertTrue(Files.exists(document) && java.util.Arrays.equals(opened, Files.readAllBytes(document)), "nothing is written");
    }

    @Test void aTitleWordCannotFindIsLossyText() throws Exception {
        String rels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\""
                + " Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/></Relationships>";
        byte[] opened = docx(p("Contract"), "", "_rels/.rels", rels);
        Files.write(document, opened);
        assertEquals("clean", check(opened, sha(opened)).getBody().get("verdict"));
        var response = check(docx(p("Contract"), "", "_rels/.rels", rels.replace("package/2006/relationships/metadata", "officedocument/2006/relationships/metadata")), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("text"), response.getBody().get("kinds"));
    }

    @Test void lostWordsAreLossyText() throws Exception {
        byte[] opened = docx(p("1. The buyer pays 100.") + p("2. Delivery within ten days.") + p("3. Governing law is Singapore."), "");
        Files.write(document, opened);
        var response = check(docx(p("1. The buyer pays 100.") + p("2. Delivery within ten days."), ""), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("text"), response.getBody().get("kinds"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> examples = (List<Map<String, Object>>) response.getBody().get("examples");
        assertEquals(1, examples.size());
        assertEquals("body", examples.get(0).get("story"));
        assertEquals("text", examples.get(0).get("kind"));
        assertTrue(((String) examples.get(0).get("before")).contains("Governing law"), examples.toString());
    }

    @Test void changedSectionsAreLossyThoughNoWordIs() throws Exception {
        String terms = "<w:p><w:pPr><w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr></w:pPr>" + run("Terms") + "</w:p>" + p("Table");
        byte[] opened = docx(terms + "<w:sectPr><w:pgSz w:w=\"16838\" w:h=\"11906\" w:orient=\"landscape\"/></w:sectPr>", "");
        Files.write(document, opened);
        assertEquals("clean", check(opened, sha(opened)).getBody().get("verdict"));
        for (String reopened : List.of(terms + "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr>", p("Terms") + p("Table") + "<w:sectPr><w:pgSz w:w=\"16838\" w:h=\"11906\"/></w:sectPr>")) {
            var response = check(docx(reopened, ""), sha(opened));
            assertEquals("lossy", response.getBody().get("verdict"));
            assertTrue(((List<?>) response.getBody().get("kinds")).contains("section"), String.valueOf(response.getBody()));
        }
    }

    /** dev-board#3197: the formula is still there, the word in it is not. */
    @Test void aWordLostInAFormulaIsLossyText() throws Exception {
        byte[] opened = docx(p("Fee:") + "<w:p>" + formula("sum=x") + "</w:p>", "");
        Files.write(document, opened);
        var response = check(docx(p("Fee:") + "<w:p>" + formula("x") + "</w:p>", ""), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("text"), response.getBody().get("kinds"));
        assertTrue(String.valueOf(response.getBody().get("examples")).contains("sum=x"), String.valueOf(response.getBody()));
        assertEquals("clean", check(opened, sha(opened)).getBody().get("verdict"));
    }

    /** The words are all there; Word could not open the one, and the other is no mail merge any more. */
    @Test void aGraphicInATextControlAndLostMailMergeSettingsAreLossy() throws Exception {
        String control = "<w:sdt><w:sdtPr><w:id w:val=\"5\"/><w:date/></w:sdtPr><w:sdtContent>%s</w:sdtContent></w:sdt>", drawing = "<w:r><w:drawing/></w:r>";
        String settings = "<w:settings xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">%s</w:settings>";
        byte[] opened = docx("<w:p>" + drawing + control.formatted(run("2 January 2026")) + "</w:p>", "", "word/settings.xml", settings.formatted("<w:mailMerge/>"));
        Files.write(document, opened);
        var response = check(docx("<w:p>" + control.formatted(drawing + run("2 January 2026")) + "</w:p>", "", "word/settings.xml", settings.formatted("")), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("control", "mailMerge"), response.getBody().get("kinds"));
        assertEquals("clean", check(opened, sha(opened)).getBody().get("verdict"));
    }

    @Test void aDateControlWithWordsForItsDateIsLossy() throws Exception {
        String control = "<w:p><w:sdt><w:sdtPr><w:id w:val=\"5\"/><w:date%s/></w:sdtPr><w:sdtContent>" + run("待定") + "</w:sdtContent></w:sdt></w:p>";
        byte[] opened = docx(control.formatted(""), "");
        Files.write(document, opened);
        var response = check(docx(control.formatted(" w:fullDate=\"待定\""), ""), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("date"), response.getBody().get("kinds"));
        assertEquals("clean", check(docx(control.formatted(""), ""), sha(opened)).getBody().get("verdict"));
    }

    private static String formula(String text) {
        return "<m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:r><m:t>" + text + "</m:t></m:r></m:oMath>";
    }

    @Test void atMostThreeExamplesAndNeverTheWholeDocument() throws Exception {
        StringBuilder before = new StringBuilder(), after = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            String clause = (i + 1) + ". " + "Clause words ".repeat(40) + i;
            before.append(p(clause)).append(p("Kept " + i));
            after.append(p("Kept " + i));
        }
        byte[] opened = docx(before.toString(), "");
        Files.write(document, opened);
        var response = check(docx(after.toString(), ""), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> examples = (List<Map<String, Object>>) response.getBody().get("examples");
        assertEquals(3, examples.size());
        for (var example : examples) assertTrue(((String) example.get("before")).length() <= 120, example.toString());
    }

    @Test void aRepeatedFootnoteIsLossyText() throws Exception {
        String clause = "<w:p>" + run("The buyer pays 100") + noteRef(2) + run(" within ten days.") + "</w:p>";
        byte[] opened = docx(clause, notes("Invoice terms."));
        Files.write(document, opened);
        byte[] reopened = docx("<w:p>" + run("The buyer pays 100") + noteRef(2) + run(" within ten days.") + noteRef(3) + "</w:p>",
                notes("Invoice terms.", "Invoice terms."));
        var response = check(reopened, sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertTrue(((List<?>) response.getBody().get("kinds")).contains("text"), String.valueOf(response.getBody()));
    }

    @Test void aTrackedChangeTurnedIntoPlainTextIsLossyRevision() throws Exception {
        byte[] opened = docx(p("Start.") + "<w:p><w:ins w:id=\"2\" w:author=\"A\">" + run("Added.") + "</w:ins></w:p>", "");
        Files.write(document, opened);
        var response = check(docx(p("Start.") + p("Added."), ""), sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("revision"), response.getBody().get("kinds"), String.valueOf(response.getBody()));
    }

    @Test void aCommentRangeCollapsedToAPointIsLossyComment() throws Exception {
        byte[] opened = docxWithComments("<w:p>" + run("Intro ") + "<w:commentRangeStart w:id=\"1\"/>" + run("Price clause")
                + "<w:commentRangeEnd w:id=\"1\"/><w:r><w:commentReference w:id=\"1\"/></w:r></w:p>");
        Files.write(document, opened);
        byte[] reopened = docxWithComments("<w:p>" + run("Intro ") + "<w:commentRangeStart w:id=\"1\"/><w:commentRangeEnd w:id=\"1\"/>"
                + run("Price clause") + "<w:r><w:commentReference w:id=\"1\"/></w:r></w:p>");
        var response = check(reopened, sha(opened));
        assertEquals("lossy", response.getBody().get("verdict"));
        assertEquals(List.of("comment"), response.getBody().get("kinds"), String.valueOf(response.getBody()));
    }

    @Test void aFileTheCheckCannotReadIsUnchecked() throws Exception {
        // An encrypted .docx is not a zip package; neither is anything else this check cannot read.
        byte[] encrypted = "\u00d0\u00cf\u0011\u00e0 not a package".getBytes(StandardCharsets.ISO_8859_1);
        Files.write(document, encrypted);
        var response = check(encrypted, sha(encrypted));
        assertEquals(200, response.getStatusCode().value());
        assertEquals("unchecked", response.getBody().get("verdict"));
        assertEquals(List.of(), response.getBody().get("kinds"));
    }

    @Test void notADocxIsUnchecked() throws Exception {
        file.setFileType("xlsx");
        byte[] bytes = docx(p("x"), "");
        Files.write(document, bytes);
        assertEquals("unchecked", check(bytes, sha(bytes)).getBody().get("verdict"));
    }

    @Test void theFileChangedOnDiskSinceTheEditorLoadedIt() throws Exception {
        byte[] loaded = docx(p("Loaded."), "");
        Files.write(document, docx(p("Replaced by the add-in."), ""));
        var response = check(loaded, sha(loaded));
        assertEquals(409, response.getStatusCode().value());
        assertEquals("DISK_CHANGED", response.getBody().get("reason"));
        assertEquals(sha(Files.readAllBytes(document)), response.getBody().get("currentSha256"));
        assertNull(response.getBody().get("verdict"));
    }

    @Test void aMissingShaIsDiskChanged() throws Exception {
        byte[] opened = docx(p("Loaded."), "");
        Files.write(document, opened);
        assertEquals(409, check(opened, null).getStatusCode().value());
    }

    @Test void needsWritePermission() throws Exception {
        byte[] opened = docx(p("Loaded."), "");
        Files.write(document, opened);
        when(members.hasWritePermission(7L, 3L)).thenReturn(false);
        assertEquals(403, check(opened, sha(opened)).getStatusCode().value());
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        when(access.isClient(7L, 3L)).thenReturn(true);
        assertEquals(403, check(opened, sha(opened)).getStatusCode().value(), "a client reads but does not write");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(null);
            assertEquals(403, controller.textBaseline("11", multipart(opened), null, sha(opened), "session", null).getStatusCode().value());
        }
    }

    @Test void anUnknownOrBinnedFileIsNotFound() throws Exception {
        byte[] opened = docx(p("Loaded."), "");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            assertEquals(404, controller.textBaseline("12", multipart(opened), null, sha(opened), "session", null).getStatusCode().value());
            assertEquals(404, controller.textBaseline("abc", multipart(opened), null, sha(opened), "session", null).getStatusCode().value());
            file.setIsDeleted(true);
            assertEquals(404, controller.textBaseline("11", multipart(opened), null, sha(opened), "session", null).getStatusCode().value());
        }
    }

    // dev-board#3186: a late check answers after a save already replaced the file. The bytes it opened stand in for
    // the file on disk, but only when they are the bytes named by sha.
    @Test void aLateCheckComparesAgainstTheBytesItOpened() throws Exception {
        byte[] opened = docx(p("1. The buyer pays 100.") + p("3. Governing law is Singapore."), "");
        Files.write(document, docx(p("Saved before the check answered."), ""));
        byte[] reopened = docx(p("1. The buyer pays 100."), "");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            var response = controller.textBaseline("11", multipart(reopened),
                    new MockMultipartFile("opened", "contract.docx", "application/octet-stream", opened), sha(opened), "session", null);
            assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
            assertEquals("lossy", response.getBody().get("verdict"));
            assertEquals(List.of("text"), response.getBody().get("kinds"));
            byte[] other = docx(p("Something else."), "");
            var mismatch = controller.textBaseline("11", multipart(reopened),
                    new MockMultipartFile("opened", "contract.docx", "application/octet-stream", other), sha(opened), "session", null);
            assertEquals(409, mismatch.getStatusCode().value(), "bytes that are not the ones named by sha do not count");
        }
    }

    // ---- helpers ----

    private ResponseEntity<Map<String, Object>> check(byte[] reopened, String sha) {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            return controller.textBaseline("11", multipart(reopened), null, sha, "session", null);
        }
    }

    private static MockMultipartFile multipart(byte[] bytes) {
        return new MockMultipartFile("file", "contract.docx", "application/octet-stream", bytes);
    }

    private static String sha(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String run(String text) { return "<w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r>"; }

    private static String p(String text) { return "<w:p>" + run(text) + "</w:p>"; }

    private static String noteRef(int id) { return "<w:r><w:footnoteReference w:id=\"" + id + "\"/></w:r>"; }

    private static String notes(String... texts) {
        StringBuilder out = new StringBuilder("<w:footnote w:id=\"-1\" w:type=\"separator\"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>"
                + "<w:footnote w:id=\"0\" w:type=\"continuationSeparator\"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote>");
        for (int i = 0; i < texts.length; i++) out.append("<w:footnote w:id=\"").append(i + 2).append("\">").append(p(texts[i])).append("</w:footnote>");
        return out.toString();
    }

    private static byte[] docxWithComments(String body) throws Exception {
        return docx(body, "", "word/comments.xml", "<?xml version=\"1.0\"?><w:comments " + W + "><w:comment w:id=\"1\" w:author=\"C\">"
                + p("Check") + "</w:comment></w:comments>");
    }

    /** A minimal .docx: body XML, footnotes (empty = none), and extra parts (name, XML, ...). */
    private static byte[] docx(String body, String footnotes, String... parts) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(out)) {
            put(zip, "[Content_Types].xml", "<?xml version=\"1.0\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    + "</Types>");
            put(zip, "word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + W + "><w:body>" + body + "</w:body></w:document>");
            if (!footnotes.isEmpty()) put(zip, "word/footnotes.xml", "<?xml version=\"1.0\"?><w:footnotes " + W + ">" + footnotes + "</w:footnotes>");
            for (int i = 0; i < parts.length; i += 2) put(zip, parts[i], parts[i + 1]);
        }
        return out.toByteArray();
    }

    private static void put(java.util.zip.ZipOutputStream zip, String name, String xml) throws Exception {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
