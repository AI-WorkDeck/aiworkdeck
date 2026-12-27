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
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OriginalRestoreTest {
    @TempDir Path root;
    private Path source;
    private ProjectFileContentService content;
    private ProjectMemberService members;
    private RetainedOriginalStore originals;

    @BeforeEach void prepare() throws Exception {
        root = root.toRealPath();
        source = Files.write(root.resolve("contract.docx"), new byte[]{0, 1, -1});
        var project = new Project(); project.setId(7L); project.setProjectType(Project.LOOSE_FILES);
        var projects = mock(ProjectRepository.class); when(projects.findById(7L)).thenReturn(Optional.of(project));
        var file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("file-uid"); file.setFileType("docx");
        file.setFilePath("projects/7/loose/one/contract.docx"); file.setExternalPath(source.toString());
        var files = mock(ProjectFileRepository.class); when(files.findById(11L)).thenReturn(Optional.of(file));
        when(files.findByProjectIdAndFilePathAndIsDeletedFalse(7L, file.getFilePath())).thenReturn(List.of(file));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.resolve("data").toString());
        var resolver = new ProjectStorageResolver(properties, projects);
        ReflectionTestUtils.setField(resolver, "projectFileRepository", files);
        var storage = new LocalFileStorageService(resolver);
        storage.save(file.getFilePath(), new ByteArrayInputStream(new byte[]{4, 5, 6}));
        var factory = mock(StorageServiceFactory.class); when(factory.getStorageService()).thenReturn(storage);
        members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, mock(WorkSessionService.class));
        originals = RetainedOriginalStore.forProject(root.resolve("data"), 7);
    }

    @Test void restoresExactOriginalAndKeepsTheReplacedCurrentDraft() throws Exception {
        var status = content.originalState(11, 7, 3L);
        assertNotNull(status.original());
        content.restoreOriginal(11, 7, 3L, status.currentSha256());
        assertArrayEquals(new byte[]{0, 1, -1}, Files.readAllBytes(source));
        var pending = content.officeDrafts(11, 7, 3L).get(0);
        assertEquals(status.original().sha256(), pending.sourceSha256());
        try (var kept = content.officeDraft(11, 7, 3L, pending.context().documentSession(), pending.id(), pending.sha256()).stream()) {
            assertArrayEquals(new byte[]{4, 5, 6}, kept.readAllBytes());
        }
        try (var kept = originals.open("file-uid")) { assertArrayEquals(new byte[]{0, 1, -1}, kept.readAllBytes()); }
    }

    @Test void aStaleRestoreDoesNotOverwriteNewerBytes() throws Exception {
        var status = content.originalState(11, 7, 3L);
        Files.writeString(source, "newer edit");
        var error = assertThrows(ProjectFileContentService.ContentWriteException.class,
                () -> content.restoreOriginal(11, 7, 3L, status.currentSha256()));
        assertEquals("CONTENT_CONFLICT", error.reason());
        assertEquals("newer edit", Files.readString(source));
    }

    @Test void originalStateBindsTheStableFileIdentityAndRestoreRejectsAReusedNumericId() throws Exception {
        var state = content.originalState(11, 7, 3L);
        assertEquals("file-uid", state.fileUid());
        var error = assertThrows(ProjectFileContentService.ContentWriteException.class,
                () -> content.restoreOriginal(11, 7, 3L, state.currentSha256(), "previous-file"));
        assertEquals("IDENTITY_CHANGED", error.reason());
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(source));
    }

    @Test void pendingExportsAreReadableAfterReopeningOnlyByTheirActorAndExactIdentity() throws Exception {
        var store = new PendingOfficeDraftStore(originals);
        var context = new PendingOfficeDraftStore.Context(3, "file-uid", "closed-document");
        var state = content.originalState(11, 7, 3L);
        var draft = store.write(context, source, state.currentSha256(), List.of(), 1);
        assertEquals(draft, content.officeDrafts(11, 7, 3L).get(0));
        try (var read = content.officeDraft(11, 7, 3L, "closed-document", draft.id(), draft.sha256()).stream()) {
            assertArrayEquals(new byte[]{4, 5, 6}, read.readAllBytes());
        }
        assertThrows(ProjectFileContentService.ContentWriteException.class,
                () -> content.officeDraft(11, 7, 3L, "other-document", draft.id(), draft.sha256()));
        when(members.hasWritePermission(7L, 4L)).thenReturn(true);
        assertTrue(content.officeDrafts(11, 7, 4L).isEmpty());
    }

    @Test void aMissingCurrentFileStillListsItsOriginalForRecovery() throws Exception {
        Files.delete(source);
        var state = content.originalState(11, 7, 3L);
        assertNotNull(state.original());
        assertNull(state.currentSha256());
    }

    @Test void accessIsCheckedAgainForRestore() throws Exception {
        var status = content.originalState(11, 7, 3L);
        when(members.hasWritePermission(7L, 3L)).thenReturn(false);
        assertThrows(ProjectFileContentService.ContentWriteException.class,
                () -> content.restoreOriginal(11, 7, 3L, status.currentSha256()));
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(source));
        assertThrows(ProjectFileContentService.ContentWriteException.class, () -> content.originalState(11, 7, 3L));
    }

    @Test void httpRoutesRestoreAndDownloadTheReplacedDraftWithFreshAuthorization() throws Exception {
        var controller = new com.checkba.controller.FileController();
        ReflectionTestUtils.setField(controller, "contentService", content);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        try (var auth = mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("owner")).thenReturn(3L);
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("other")).thenReturn(4L);
            var state = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/files/11/original")
                    .param("projectId", "7").header("X-Session-Id", "owner")).andReturn().getResponse();
            assertEquals(200, state.getStatus());
            String digest = json.readTree(state.getContentAsString()).path("data").path("currentSha256").asText();
            var restored = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/files/11/original/restore")
                    .param("projectId", "7").header("X-Session-Id", "owner").contentType("application/json")
                    .content(json.writeValueAsBytes(java.util.Map.of("expectedSha256", digest, "fileUid", "file-uid"))))
                    .andReturn().getResponse();
            assertEquals(200, restored.getStatus());
            assertArrayEquals(new byte[]{0, 1, -1}, Files.readAllBytes(source));
            var listed = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/files/11/office-drafts")
                    .param("projectId", "7").header("X-Session-Id", "owner")).andReturn().getResponse();
            assertEquals(200, listed.getStatus());
            var draft = json.readTree(listed.getContentAsString()).path("data").get(0);
            String url = "/api/files/11/office-drafts/" + draft.path("id").asText();
            var read = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
                    .param("projectId", "7").param("documentSession", draft.path("context").path("documentSession").asText())
                    .param("sha256", draft.path("sha256").asText()).header("X-Session-Id", "owner")).andReturn().getResponse();
            assertEquals(200, read.getStatus());
            assertArrayEquals(new byte[]{4, 5, 6}, read.getContentAsByteArray());
            var denied = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/files/11/original")
                    .param("projectId", "7").header("X-Session-Id", "other")).andReturn().getResponse();
            assertEquals(403, denied.getStatus());
        }
    }
}
