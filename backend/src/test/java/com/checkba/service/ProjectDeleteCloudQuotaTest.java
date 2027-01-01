// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.storage.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectDeleteCloudQuotaTest {
    final ProjectRepository projects = mock(ProjectRepository.class);
    final ProjectFileRepository files = mock(ProjectFileRepository.class);
    final ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
    final EntityManager entityManager = mock(EntityManager.class);
    final StorageServiceFactory factory = mock(StorageServiceFactory.class);
    final CloudStorageQuotaService quota = mock(CloudStorageQuotaService.class);
    final ProjectCleanupService cleanups = mock(ProjectCleanupService.class);
    final ProjectService service = new ProjectService(projects, mock(ProjectMemberRepository.class), mock(UserRepository.class),
            files, mock(ProjectProfileFieldRepository.class), mock(TushareService.class), mock(ProjectVariableService.class),
            mock(com.checkba.service.telemetry.TelemetryService.class), resolver,
            mock(com.checkba.version.ProjectRepoService.class), mock(com.checkba.version.memory.MemoryRepoService.class),
            mock(MemoryRemoteRepository.class), mock(CompletionEntryRepository.class),
            mock(org.springframework.context.ApplicationEventPublisher.class));

    @BeforeEach void setup() {
        var sessions = mock(com.checkba.version.WorkSessionService.class);
        doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; })
                .when(sessions).runProjectDeletion(anyLong(), any());
        ReflectionTestUtils.setField(service, "workSessions", sessions);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        ReflectionTestUtils.setField(service, "cloudStorageQuota", quota);
        ReflectionTestUtils.setField(service, "storageServiceFactory", factory);
        ReflectionTestUtils.setField(service, "cleanups", cleanups);
        when(quota.isEnabled()).thenReturn(true);
        when(resolver.projectRoot(1L)).thenReturn(Path.of("/synthetic/projects/1"));
        when(entityManager.find(Project.class, 1L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(new Project());
        var query = mock(jakarta.persistence.Query.class, RETURNS_SELF);
        doReturn(1).when(query).executeUpdate();
        when(entityManager.createQuery(anyString())).thenReturn(query);
        var noRows = mock(jakarta.persistence.TypedQuery.class, RETURNS_SELF);
        doReturn(List.of()).when(noRows).getResultList();
        when(entityManager.createQuery(anyString(), any(Class.class))).thenReturn(noRows);
        when(files.findByProjectId(1L)).thenReturn(List.of(file("projects/1/a.txt", false), file("legacy/b.txt", false),
                file("projects/2/of-another-case.txt", false), file("legacy/folder", true)));
    }

    /** 提交之前一个字节都不碰；不在案卷目录里的旧存储对象交给提交后的清理。 */
    @Test void anOrdinaryDeletionTouchesNoStoredObjectBeforeItsCommit() {
        service.deleteProject(1L);

        var order = inOrder(quota, entityManager, cleanups, projects);
        order.verify(quota).lockProjectForWrite(1L);
        order.verify(entityManager).find(Project.class, 1L, LockModeType.PESSIMISTIC_WRITE);
        order.verify(cleanups).begin(1L);
        order.verify(cleanups).register(1L, true, false, false, false, List.of("legacy/b.txt"));
        order.verify(projects).deleteById(1L);
        verifyNoInteractions(factory);
    }

    @Test void whatCannotBeRegisteredIsNotDeleted() {
        doThrow(new IllegalStateException("synthetic")).when(cleanups).register(anyLong(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any());

        assertThrows(IllegalStateException.class, () -> service.deleteProject(1L));

        verify(entityManager, never()).createQuery(anyString());
        verify(projects, never()).deleteById(anyLong());
        verifyNoInteractions(factory);
    }

    private static ProjectFile file(String path, boolean folder) {
        var file = new ProjectFile(); file.setFilePath(path); file.setIsFolder(folder);
        return file;
    }
}
