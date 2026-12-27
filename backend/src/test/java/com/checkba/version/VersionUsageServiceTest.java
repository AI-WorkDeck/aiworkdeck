// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.service.ProjectService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class VersionUsageServiceTest {
    private static final long USER = 3;
    @TempDir Path root;
    private final ProjectService projects = mock(ProjectService.class);

    @Test void countsEveryProjectOfTheUserLargestFirst() throws Exception {
        var repo = repo();
        repo.objects().put(1, new ByteArrayInputStream(new byte[1000]));
        repo.objects().put(2, new ByteArrayInputStream(new byte[5000]));
        Files.write(repo.objects().projectRoot(1).resolve("has-clones"), new byte[0]);
        var list = List.of(project(1, "甲"), project(2, "乙"), project(4, "空"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        var service = new VersionUsageService(projects, repo);

        assertFalse(service.usage(USER, false).counted(), "asking alone starts nothing");
        assertTrue(service.usage(USER, true).counting());
        var usage = finished(service);
        assertEquals(6000, usage.totalBytes());
        assertEquals(List.of("乙", "甲"), usage.projects().stream().map(VersionUsageService.ProjectUsage::name).toList());
        assertTrue(usage.upTo());
        assertFalse(usage.projects().get(0).upTo());
        assertFalse(usage.incomplete());
    }

    @Test void includesTheRepositoryItself() throws Exception {
        var repo = repo();
        Files.writeString(Files.createDirectories(root.resolve("projects/7")).resolve("合同.txt"), "正文");
        repo.init(7, "Tester", "tester@example.test");
        assertTrue(repo.diskUsageBytes(7) > 0);
        assertEquals(repo.repoSizeBytes(7), repo.diskUsageBytes(7));
    }

    @Test void oneCountAtATimeAndTheOldResultStaysVisible() throws Exception {
        var repo = mock(ProjectRepoService.class, RETURNS_DEEP_STUBS);
        var list = List.of(project(1, "甲"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        when(repo.diskUsageBytes(1)).thenReturn(10L);
        var service = new VersionUsageService(projects, repo);
        service.usage(USER, true);
        finished(service);

        var release = new CountDownLatch(1);
        when(repo.diskUsageBytes(1)).thenAnswer(call -> { release.await(); return 20L; });
        service.usage(USER, true);
        var during = service.usage(USER, true);
        assertTrue(during.counting());
        assertEquals(10, during.totalBytes());
        release.countDown();
        assertEquals(20, finished(service).totalBytes());
        verify(projects, times(2)).getUserProjects(USER);
    }

    @Test void aProjectThatCannotBeReadIsReported() throws Exception {
        var repo = mock(ProjectRepoService.class, RETURNS_DEEP_STUBS);
        var list = List.of(project(1, "甲"), project(2, "乙"));
        when(projects.getUserProjects(anyLong())).thenReturn(list);
        when(repo.diskUsageBytes(1)).thenThrow(new IOException("unreadable"));
        when(repo.diskUsageBytes(2)).thenReturn(7L);
        var service = new VersionUsageService(projects, repo);
        service.usage(USER, true);
        var usage = finished(service);
        assertTrue(usage.incomplete());
        assertEquals(7, usage.totalBytes());
    }

    private ProjectRepoService repo() {
        var props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        return new ProjectRepoService(new ProjectStorageResolver(props, null));
    }

    private static Project project(long id, String name) {
        Project project = new Project();
        project.setId(id);
        project.setName(name);
        return project;
    }

    private static VersionUsageService.Usage finished(VersionUsageService service) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            var usage = service.usage(USER, false);
            if (!usage.counting()) return usage;
            Thread.sleep(10);
        }
        return fail("the count did not finish");
    }
}
