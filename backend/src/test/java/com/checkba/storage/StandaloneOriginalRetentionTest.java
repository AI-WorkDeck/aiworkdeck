// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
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

class StandaloneOriginalRetentionTest {
    @TempDir Path root;
    private final String key = "projects/7/loose/one/contract.docx";

    private LocalFileStorageService storage(Path source) throws Exception {
        var project = new Project(); project.setId(7L); project.setProjectType(Project.LOOSE_FILES);
        var projects = mock(ProjectRepository.class);
        when(projects.findById(7L)).thenReturn(Optional.of(project));
        var file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("file-uid");
        file.setFilePath(key); file.setExternalPath(source.toRealPath().toString());
        var files = mock(ProjectFileRepository.class);
        when(files.findByProjectIdAndFilePathAndIsDeletedFalse(7L, key)).thenReturn(List.of(file));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.resolve("data").toString());
        var resolver = new ProjectStorageResolver(properties, projects);
        ReflectionTestUtils.setField(resolver, "projectFileRepository", files);
        return new LocalFileStorageService(resolver);
    }

    @Test void firstOverwriteKeepsExactOriginalAndSecondSaveDoesNotReplaceIt() throws Exception {
        Path source = Files.write(root.resolve("contract.docx"), new byte[]{0, 1, -1});
        var storage = storage(source);
        storage.save(key, new ByteArrayInputStream(new byte[]{4, 5}));
        storage.save(key, new ByteArrayInputStream(new byte[]{6, 7}));
        var originals = RetainedOriginalStore.forProject(root.resolve("data"), 7);
        try (var input = originals.open("file-uid")) { assertArrayEquals(new byte[]{0, 1, -1}, input.readAllBytes()); }
        assertArrayEquals(new byte[]{6, 7}, Files.readAllBytes(source));
    }

    @Test void failedOriginalCopyBlocksTheActualOverwrite() throws Exception {
        Path source = Files.writeString(root.resolve("contract.docx"), "original");
        var storage = storage(source);
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("data/retained-originals"), "blocked");
        assertThrows(StorageException.class, () -> storage.save(key, new ByteArrayInputStream(new byte[]{9})));
        assertEquals("original", Files.readString(source));
    }

    @Test void ordinaryProjectSaveCreatesNoDuplicateOriginal() throws Exception {
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.resolve("data").toString());
        var storage = new LocalFileStorageService(new ProjectStorageResolver(properties, null));
        storage.save("projects/8/contract.docx", new ByteArrayInputStream(new byte[]{1}));
        storage.save("projects/8/contract.docx", new ByteArrayInputStream(new byte[]{2}));
        assertFalse(Files.exists(root.resolve("data/retained-originals")));
    }
}
