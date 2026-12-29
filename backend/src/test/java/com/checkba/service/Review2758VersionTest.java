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

class Review2758VersionTest {
    @TempDir Path root;
    private VersionException commitFailure;

    private void run(String label, Prep prep) throws Exception {
        root = root.toRealPath();
        var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
        var projects = mock(ProjectRepository.class);
        when(projects.findById(7L)).thenReturn(Optional.of(project));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.toString());
        var resolver = new ProjectStorageResolver(properties, projects);
        var repos = spy(new ProjectRepoService(resolver));
        Path source = root.resolve("projects/7/contract.docx");
        Files.createDirectories(source.getParent());
        byte[] original = Files.readAllBytes(Path.of(getClass().getResource("/office-loss-2891/source/contract.docx").toURI()));
        byte[] edited = Files.readAllBytes(Path.of(getClass().getResource("/office-loss-2891/exported/contract.docx").toURI()));
        repos.init(7, "Tester", "tester@example.test");
        prep.apply(root);
        if (commitFailure != null) doThrow(commitFailure).when(repos).commitAll(anyLong(), any(), any(), any(), any(), any());
        Files.write(source, original);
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
        try {
            content.upload(11, 7, 3L, new ByteArrayInputStream(edited), edited.length, null, true, null,
                new ProjectFileContentService.SaveOrder("first-editor-session", 1));
        } catch (Exception e) { System.out.println("REVIEW " + label + ": " + e.getClass().getSimpleName() + " " + e.getMessage()
                + " sourceUnchanged=" + java.util.Arrays.equals(original, Files.readAllBytes(source))); throw e; }
        assertArrayEquals(edited, Files.readAllBytes(source));
        if (!label.equals("plain")) try (var kept = RetainedOriginalStore.forProject(root, 7).open(file.getUid())) {
            assertArrayEquals(original, kept.readAllBytes(), "version-proof failure falls back to an exact original copy");
        }
    }
    interface Prep { void apply(Path root) throws Exception; }
    @Test void baseline() throws Exception { run("plain", r -> {}); }
    // RED: master saves here; the PR refuses.
    @Test void redSaveWhileAnAdoptConflictWaits() throws Exception { run("adopt-conflict", r -> {
        try (var git = org.eclipse.jgit.api.Git.open(r.resolve("repos/project-7.git").toFile())) {
            Files.writeString(r.resolve("repos/project-7.git/MERGE_HEAD"), git.getRepository().resolve("HEAD").name() + "\n");
        } }); }
    @Test void redSaveFileTheLawyersGitignoreExcludes() throws Exception { run("gitignored", r -> Files.writeString(r.resolve("projects/7/.gitignore"), "*.docx\n")); }
    // Merge with master's dev-board#2913: another program writing a large file in the project fails the history commit.
    @Test void saveWhileAnotherProjectFileKeepsChanging() throws Exception {
        commitFailure = new VersionException("wrapped", VersionException.fileChanging("interview.mp4"));
        run("file-changing", r -> {});
    }
    @Test void otherHistoryFailuresStillStopTheSave() {
        commitFailure = new VersionException("broken repository");
        assertThrows(VersionException.class, () -> run("history-broken", r -> {}));
    }
}
