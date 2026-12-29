// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.*;
import com.checkba.version.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.TaskScheduler;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectFirstSaveOriginalTest {
    @TempDir Path root;

    private byte[] office(String folder) throws Exception {
        return Files.readAllBytes(Path.of(getClass().getResource("/office-loss-2891/" + folder + "/contract.docx").toURI()));
    }

    private void firstSave(boolean importedAfterInitialVersion) throws Exception {
        firstSave(importedAfterInitialVersion, true);
    }

    private void firstSave(boolean importedAfterInitialVersion, boolean versionEnabled) throws Exception {
        root = root.toRealPath();
        var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
        var projects = mock(ProjectRepository.class);
        when(projects.findById(7L)).thenReturn(Optional.of(project));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.toString());
        var resolver = new ProjectStorageResolver(properties, projects);
        var repos = new ProjectRepoService(resolver);
        Path source = root.resolve("projects/7/contract.docx");
        Files.createDirectories(source.getParent());
        byte[] original = office("source"), edited = office("exported");
        if (versionEnabled && importedAfterInitialVersion) repos.init(7, "Tester", "tester@example.test");
        Files.write(source, original);
        if (versionEnabled && !importedAfterInitialVersion) repos.init(7, "Tester", "tester@example.test");
        var file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUserId(3L);
        file.setUid("original-test-file"); file.setName("contract.docx"); file.setFileType("docx"); file.setFilePath("projects/7/contract.docx");
        var files = mock(ProjectFileRepository.class);
        when(files.findById(11L)).thenReturn(Optional.of(file));
        var members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        var factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        var sessions = new WorkSessionService(repos, mock(ProjectTreeManifestService.class),
                mock(WorkSessionRepository.class), mock(TaskScheduler.class), files, event -> {});
        var content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, sessions);
        content.upload(11, 7, 3L, new ByteArrayInputStream(edited), edited.length, null, true, null,
                new ProjectFileContentService.SaveOrder("first-editor-session", 1));
        assertArrayEquals(edited, Files.readAllBytes(source));
        if (!versionEnabled) {
            var retained = RetainedOriginalStore.forProject(root, 7);
            try (var input = retained.open(file.getUid())) { assertArrayEquals(original, input.readAllBytes()); }
            return;
        }
        assertArrayEquals(original, repos.readBlobAtCommit(7, "HEAD", "contract.docx"),
                "The first replacement must leave the incoming original available in project versions");
        assertFalse(Files.exists(root.resolve("retained-originals")), "A working project version needs no duplicate original");
    }

    @Test void unavailableVersionHistoryKeepsARecoverableOriginalInstead() throws Exception { firstSave(false, false); }

    @Test void existingVersionHoldsExactIncomingBytes() throws Exception { firstSave(false); }
    @Test void newlyImportedFileIsRecordedBeforeItsFirstReplacement() throws Exception { firstSave(true); }
}
