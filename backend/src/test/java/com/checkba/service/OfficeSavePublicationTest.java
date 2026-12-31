// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.*;
import com.checkba.version.WorkSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OfficeSavePublicationTest {
    @TempDir Path root;
    private ProjectFileContentService content;
    private ProjectFile file;
    private Path source;
    private ProjectFileRepository files;
    private ProjectMemberService members;
    private ProjectStorageResolver resolver;
    private StorageServiceFactory factory;
    private Path fixture(String folder, String name) throws Exception {
        return Path.of(getClass().getResource("/office-loss-2891/" + folder + "/" + name).toURI());
    }
    @BeforeEach void prepare() throws Exception {
        var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
        var projects = mock(ProjectRepository.class); when(projects.findById(7L)).thenReturn(Optional.of(project));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.toString());
        resolver = new ProjectStorageResolver(properties, projects);
        source = root.resolve("projects/7/contract.docx"); Files.createDirectories(source.getParent());
        file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("file-uid");
        file.setFilePath("projects/7/contract.docx"); file.setFileType("docx"); file.setName("Contract.docx.bak");
        files = mock(ProjectFileRepository.class); when(files.findById(11L)).thenReturn(Optional.of(file));
        members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        factory = mock(StorageServiceFactory.class); when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, mock(WorkSessionService.class));
    }
    private byte[] preparePair(String name) throws Exception {
        Files.copy(fixture("source", name), source);
        file.setFileSize(Files.size(source));
        return Files.readAllBytes(fixture("exported", name));
    }
    private ProjectFileContentService.UploadResult save(byte[] bytes, long sequence, Set<String> accepted) throws Exception {
        return content.upload(11, 7, 3L, new ByteArrayInputStream(bytes), bytes.length, null, true, null,
                new ProjectFileContentService.SaveOrder("open-one", sequence), accepted);
    }

    private ProjectFileContentService.SaveOrder pendingInputOrder() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setParameter("saveSession", "open-one"); request.setParameter("saveSeq", "1");
        // Older hosts may still send this header; it must not suppress normal publication.
        request.addHeader("X-AWD-Office-Input-Pending", "1");
        return org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.checkba.controller.FileController.class, "saveOrder", request);
    }

    @Test void pendingInputDoesNotPreventLosslessModelPublicationOrOriginalRetention() throws Exception {
        byte[] exported = preparePair("contract.docx"), original = Files.readAllBytes(source);
        assertTrue(content.upload(11, 7, 3L, new ByteArrayInputStream(exported), exported.length, null, true, null,
                pendingInputOrder(), Set.of()).complete());
        assertArrayEquals(exported, Files.readAllBytes(source));
        try (var input = RetainedOriginalStore.forProject(root, 7).open("file-uid")) { assertArrayEquals(original, input.readAllBytes()); }
    }

    @Test void pendingInputDoesNotBypassContentLossInspection() throws Exception {
        byte[] exported = preparePair("smartart-minimal.docx"), original = Files.readAllBytes(source);
        var error = assertThrows(ProjectFileContentService.OfficeLossException.class, () ->
                content.upload(11, 7, 3L, new ByteArrayInputStream(exported), exported.length, null, true, null,
                        pendingInputOrder(), Set.of()));
        assertEquals("OFFICE_CONTENT_LOSS", error.reason());
        assertArrayEquals(original, Files.readAllBytes(source));
        assertFalse(error.draft().findings().isEmpty());
    }

    @Test void actualLosslessUploadPublishesWithoutAQuestionAndKeepsTheOriginal() throws Exception {
        byte[] exported = preparePair("contract.docx"), original = Files.readAllBytes(source);
        assertTrue(save(exported, 1, Set.of()).complete());
        assertArrayEquals(exported, Files.readAllBytes(source));
        try (var input = RetainedOriginalStore.forProject(root, 7).open("file-uid")) { assertArrayEquals(original, input.readAllBytes()); }
    }

    @Test void actualLossyUploadWaitsWithoutReplacingAnySourceBytes() throws Exception {
        byte[] exported = preparePair("smartart-minimal.docx"), original = Files.readAllBytes(source);
        var error = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> save(exported, 1, Set.of()));
        assertEquals("OFFICE_CONTENT_LOSS", error.reason());
        assertArrayEquals(original, Files.readAllBytes(source));
        var drafts = new PendingOfficeDraftStore(RetainedOriginalStore.forProject(root, 7));
        try (var input = drafts.open(error.draft().context(), error.draft().id())) { assertArrayEquals(exported, input.readAllBytes()); }
    }

    @Test void explicitMatchingConsentAllowsTheSaveButStillRetainsTheOriginal() throws Exception {
        byte[] exported = preparePair("smartart-minimal.docx"), original = Files.readAllBytes(source);
        var error = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> save(exported, 1, Set.of()));
        Set<String> accepted = error.draft().findings().stream().map(value -> value.fingerprint()).collect(java.util.stream.Collectors.toSet());
        assertTrue(save(exported, 2, accepted).complete());
        assertArrayEquals(exported, Files.readAllBytes(source));
        try (var input = RetainedOriginalStore.forProject(root, 7).open("file-uid")) { assertArrayEquals(original, input.readAllBytes()); }
    }

    @Test void httpRefusalIncludesTheDurableDraftAndProofThatPublicationDidNotStart() throws Exception {
        byte[] exported = preparePair("smartart-minimal.docx");
        var controller = new com.checkba.controller.FileController();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "contentService", content);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "storageServiceFactory", factory);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "projectFileRepository", files);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "projectMemberService", members);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "storageResolver", resolver);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "fileAccess", mock(ProjectFileAccessService.class));
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setContentType("application/octet-stream"); request.setContent(exported);
        request.setParameter("mustExist", "1"); request.setParameter("saveSession", "open-one"); request.setParameter("saveSeq", "1");
        try (var auth = mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("session")).thenReturn(3L);
            var response = controller.uploadFile("11", null, null, "session", null, request);
            assertEquals(422, response.getStatusCode().value());
            assertEquals("OFFICE_CONTENT_LOSS", response.getBody().get("reason"));
            assertEquals("not_started", response.getBody().get("writeState"));
            assertNotNull(response.getBody().get("draft"));
        }
    }

    @Test void aPartialOfficeReplacementIsStoppedBeforeTheFirstChunkOverwritesTheSource() throws Exception {
        byte[] exported = preparePair("contract.docx"), original = Files.readAllBytes(source);
        var error = assertThrows(ProjectFileContentService.ContentWriteException.class, () -> content.upload(11, 7, 3L,
                new ByteArrayInputStream(exported, 0, 20), 20, 0L, true, String.valueOf(exported.length),
                new ProjectFileContentService.SaveOrder("open-one", 1), Set.of()));
        assertEquals("OFFICE_COMPLETE_EXPORT_REQUIRED", error.reason());
        assertArrayEquals(original, Files.readAllBytes(source));
    }

    // dev-board#3193: a new file is created blank and then filled, so its own first content used to be refused.

    /** What a password-protected or damaged document looks like to the inspection: bytes it cannot open. */
    private final byte[] unreadable = "not a package this server can inspect".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private void blank(String extension, NewDocumentTemplates.Paper paper, String language) throws Exception {
        source = root.resolve("projects/7/new." + extension);
        file.setFilePath("projects/7/new." + extension); file.setFileType(extension);
        Files.deleteIfExists(source);
        try (var in = NewDocumentTemplates.open(NewDocumentTemplates.resourceFor(extension, paper, language))) { Files.copy(in, source); }
        file.setFileSize(Files.size(source));
    }
    private ProjectFileContentService.UploadResult fill(byte[] bytes, long incoming, Long offset, String total,
                                                       ProjectFileContentService.SaveOrder order) throws Exception {
        return content.upload(11, 7, 3L, new ByteArrayInputStream(bytes), incoming, offset, false, total, order, Set.of());
    }
    private void refused(String reason, org.junit.jupiter.api.function.Executable upload) throws Exception {
        byte[] before = Files.readAllBytes(source);
        assertEquals(reason, assertThrows(ProjectFileContentService.ContentWriteException.class, upload).reason());
        assertArrayEquals(before, Files.readAllBytes(source));
    }

    @ParameterizedTest @CsvSource({"docx,A4,zh-CN", "docx,A4,en-US", "docx,LETTER,zh-CN", "docx,LETTER,en-US",
            "xlsx,A4,zh-CN", "xlsx,LETTER,zh-CN", "pptx,A4,zh-CN"})
    void aNewFileTakesItsOwnFirstContentEvenWhenItCannotBeInspected(String extension, NewDocumentTemplates.Paper paper, String language) throws Exception {
        blank(extension, paper, language);
        assertTrue(fill(unreadable, unreadable.length, null, null, null).complete());
        assertArrayEquals(unreadable, Files.readAllBytes(source));
        blank(extension, paper, language);
        assertTrue(fill(unreadable, -1, 0L, String.valueOf(unreadable.length), null).complete());
        assertArrayEquals(unreadable, Files.readAllBytes(source));
    }

    @Test void aNewFileFromTheDeploymentsOwnTemplateTakesItsFirstContent() throws Exception {
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.toString());
        Path template = root.resolve("firm.docx"); Files.copy(fixture("source", "contract.docx"), template);
        properties.getLocal().setTemplatePath(template.toString());
        when(factory.getStorageService()).thenReturn(new LocalFileStorageService(new ProjectStorageResolver(properties, mock(ProjectRepository.class))));
        Files.copy(template, source);
        assertTrue(fill(unreadable, unreadable.length, null, null, null).complete());
        assertArrayEquals(unreadable, Files.readAllBytes(source));
    }

    @Test void sendingTheSameFileAgainAfterALostAnswerIsNotRefused() throws Exception {
        blank("docx", NewDocumentTemplates.Paper.A4, "zh-CN");
        fill(unreadable, unreadable.length, 0L, String.valueOf(unreadable.length), null);
        assertTrue(fill(unreadable, unreadable.length, 0L, String.valueOf(unreadable.length), null).complete());
        assertArrayEquals(unreadable, Files.readAllBytes(source));
    }

    @Test void contentAlreadyInTheFileIsStillInspected() throws Exception {
        blank("docx", NewDocumentTemplates.Paper.A4, "zh-CN");
        fill(unreadable, unreadable.length, null, null, null);
        byte[] other = "another file nobody can inspect".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        refused("OFFICE_CONTENT_LOSS", () -> fill(other, other.length, null, null, null));
        byte[] lossy = preparePairAt("smartart-minimal.docx");
        refused("OFFICE_CONTENT_LOSS", () -> fill(lossy, lossy.length, null, null, null));
    }
    private byte[] preparePairAt(String name) throws Exception { Files.delete(source); return preparePair(name); }

    @Test void onlyAWholeFileCountsAsAFirstUpload() throws Exception {
        blank("docx", NewDocumentTemplates.Paper.A4, "zh-CN");
        String whole = String.valueOf(unreadable.length + 1);
        refused("OFFICE_COMPLETE_EXPORT_REQUIRED", () -> fill(unreadable, unreadable.length, 0L, whole, null));
        refused("OFFICE_COMPLETE_EXPORT_REQUIRED", () -> fill(unreadable, unreadable.length, 10L, null, null));
        // No length was announced, or a different one, or it is one piece of several: nothing shows the file is whole.
        refused("OFFICE_CONTENT_LOSS", () -> fill(unreadable, -1, null, null, null));
        refused("OFFICE_CONTENT_LOSS", () -> fill(unreadable, unreadable.length + 1, null, null, null));
        refused("OFFICE_CONTENT_LOSS", () -> fill(unreadable, unreadable.length, 0L, null, null));
    }

    @Test void anEditorsSaveOfABlankDocumentIsStillInspected() throws Exception {
        blank("docx", NewDocumentTemplates.Paper.A4, "zh-CN");
        refused("OFFICE_CONTENT_LOSS", () -> fill(unreadable, unreadable.length, null, null,
                new ProjectFileContentService.SaveOrder("open-one", 1)));
    }
}
