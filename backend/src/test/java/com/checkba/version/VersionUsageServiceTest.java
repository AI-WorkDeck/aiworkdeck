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
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;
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
        assertTrue(usage.totalBytes() >= 6000);
        assertEquals(repo.diskUsageBytes(1) + repo.diskUsageBytes(2), usage.totalBytes());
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
        assertTrue(repo.diskUsageBytes(7) >= repo.repoSizeBytes(7));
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

    @Test void manySmallFilesCountTheSpaceTheyReallyTake() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/stat")));
        var repo = repo();
        for (int i = 0; i < 512; i++) {
            repo.objects().put(7, new ByteArrayInputStream(ByteBuffer.allocate(4).putInt(i).array()));
        }
        long reported = repo.diskUsageBytes(7);
        long allocated = allocatedBytes(repo.objects().projectRoot(7));
        System.out.println("SMALL_OBJECTS reported=" + reported + " allocated=" + allocated);
        assertTrue(allocated >= 512 * 512L);
        assertTrue(reported >= allocated, "the number must not be lower than the space the files take");
    }

    @Test void theNumberIncludesTheResourceForkThatIsStored() throws Exception {
        assumeTrue(Files.getFileStore(root).type().equals("apfs"));
        var repo = repo();
        Path source = Files.write(Files.createDirectories(root.resolve("projects/7")).resolve("fork.mp4"), new byte[]{7});
        byte[] fork = new byte[8 * 1024 * 1024];
        new Random(19).nextBytes(fork);
        Files.write(source.resolve("..namedfork/rsrc"), fork);
        repo.init(7, "Tester", "tester@example.test");
        var object = repo.objects().list(7).get(0);
        assertTrue(repo.objects().hasClones(7));
        assertArrayEquals(fork, Files.readAllBytes(repo.objects().path(7, object.sha256()).resolve("..namedfork/rsrc")));
        Files.delete(source);
        long reported = repo.diskUsageBytes(7);
        System.out.println("RESOURCE_FORK reported=" + reported + " fork=" + fork.length);
        assertTrue(reported >= fork.length, "\"up to\" must not be lower than what the stored file takes");
    }

    @Test void aFolderThatCannotBeOpenedIsNotShownAsEmpty() throws Exception {
        var repo = repo();
        Files.writeString(Files.createDirectories(root.resolve("projects/7")).resolve("合同.txt"), "正文");
        repo.init(7, "Tester", "tester@example.test");
        repo.objects().put(7, new ByteArrayInputStream(new byte[]{1}));
        var list = List.of(project(7, "甲"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        for (Path parent : List.of(repo.gitDir(7).getParent(), repo.objects().projectRoot(7).getParent())) {
            var before = Files.getPosixFilePermissions(parent);
            try {
                Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("---------"));
                assumeFalse(Files.isReadable(parent));
                var service = new VersionUsageService(projects, repo);
                service.usage(USER, true);
                var usage = finished(service);
                System.out.println("UNREADABLE " + parent.getFileName() + " total=" + usage.totalBytes()
                        + " incomplete=" + usage.incomplete());
                assertTrue(usage.incomplete(), "a folder that cannot be opened is not an empty folder");
                assertTrue(usage.projects().isEmpty(), "no part of a number");
            } finally {
                Files.setPosixFilePermissions(parent, before);
            }
        }
    }

    @Test void anUnpluggedDiskIsNotShownAsEmpty() throws Exception {
        var repo = repo();
        repo.objects().put(7, new ByteArrayInputStream(new byte[]{1}));
        Path away = root.resolveSibling(root.getFileName() + "-away");
        Files.move(root, away);
        try {
            assertThrows(IOException.class, () -> repo.diskUsageBytes(7));
        } finally {
            Files.move(away, root);
        }
        assertTrue(repo.diskUsageBytes(7) > 0);
    }

    @Test void anEstimateIsMarkedAsOne() throws Exception {
        var repo = repo();
        repo.objects().put(1, new ByteArrayInputStream(new byte[]{1}));
        repo.setDiskUsageForTest(new DiskUsage(null, null));
        var list = List.of(project(1, "甲"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        var service = new VersionUsageService(projects, repo);
        service.usage(USER, true);
        var usage = finished(service);
        assertTrue(usage.approximate());
        assertEquals(4096, usage.totalBytes());
    }

    /** Blocks given to the files themselves, asked from the system without du. */
    private static long allocatedBytes(Path dir) throws Exception {
        boolean mac = System.getProperty("os.name").startsWith("Mac");
        var process = new ProcessBuilder("find", dir.toString(), "-type", "f", "-exec", "/usr/bin/stat",
                mac ? "-f" : "-c", "%b", "{}", "+").start();
        long blocks = new String(process.getInputStream().readAllBytes()).lines().mapToLong(Long::parseLong).sum();
        assertEquals(0, process.waitFor());
        return blocks * 512;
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
