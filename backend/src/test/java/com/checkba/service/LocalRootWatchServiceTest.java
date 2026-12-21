// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.version.WorkSessionService;
import io.methvin.watcher.hashing.FileHash;
import io.methvin.watcher.hashing.FileHasher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 文件夹监听的性能契约：**建立监听时不许读文件内容**。
 *
 * 背景见 {@link LocalRootWatchService#WATCH_FILE_HASHER}——DirectoryWatcher 默认的内容哈希
 * 会在 watchAsync 时把整棵树逐字节读一遍，在 iCloud「优化 Mac 储存空间」的文件夹上
 * 等价于「打开项目 = 把整个文件夹拉回本地」。
 *
 * 测试用命名管道（FIFO）扮演「未下载的 iCloud 文件」：stat 秒回、read 会一直挂着，
 * 正是 dataless 占位文件的行为放大版。换回内容哈希，本用例会直接超时。
 */
class LocalRootWatchServiceTest {

    @Test
    void startupReturnsWhileExistingProjectLookupIsBlockedAndRunsOnlyOnce() throws Exception {
        var repository = mock(com.checkba.repository.ProjectRepository.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(repository.findByLocalRootIsNotNull()).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return List.of();
        });
        var service = new LocalRootWatchService(repository, mock(LocalProjectService.class),
                mock(LocalProjectFileChangeService.class));
        var caller = Executors.newSingleThreadExecutor();
        try {
            var readyListener = caller.submit(service::onStartup);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> readyListener.get(1, TimeUnit.SECONDS),
                    "Ready listener must not wait for the existing-project scan");
            service.onStartup();
            release.countDown();
            var startup = (java.util.concurrent.Future<?>)
                    org.springframework.test.util.ReflectionTestUtils.getField(service, "startupTask");
            startup.get(5, TimeUnit.SECONDS);
            verify(repository).findByLocalRootIsNotNull();
        } finally {
            release.countDown();
            service.shutdown();
            caller.shutdownNow();
        }
    }

    @Test
    void shutdownRejectsLateOpenAndStartup(@TempDir Path dir) {
        var repository = mock(com.checkba.repository.ProjectRepository.class);
        var service = new LocalRootWatchService(repository, mock(LocalProjectService.class),
                mock(LocalProjectFileChangeService.class));
        try {
            service.shutdown();
            assertFalse(service.ensureWatch(1L, dir.toString()));
            assertFalse(service.isWatching(1L));
            assertDoesNotThrow(service::onStartup);
            verifyNoInteractions(repository);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void watchFileHasherReadsMetadataOnlyAndNeverBlocksOnFileContent(@TempDir Path dir) throws Exception {
        assumeTrue(!System.getProperty("os.name").toLowerCase().startsWith("win"), "命名管道是 POSIX 特性");
        Path evicted = dir.resolve("evicted.docx");
        assumeTrue(new ProcessBuilder("mkfifo", evicted.toString()).start().waitFor() == 0,
                "mkfifo 不可用，跳过");

        FileHash hash = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> LocalRootWatchService.WATCH_FILE_HASHER.hash(evicted),
                "指纹算法读了文件内容——在 iCloud 文件夹上这会把每个文件都下载一遍");

        // DirectoryWatcher 的 pathHashes 是 ConcurrentSkipListMap，塞 null 会 NPE 掀掉监听线程
        assertNotNull(hash, "指纹不能为 null");
        assertNotSame(FileHasher.DEFAULT_FILE_HASHER, LocalRootWatchService.WATCH_FILE_HASHER,
                "默认哈希是「完整读一遍文件」，不能用在用户自己的文件夹上");
    }

    /**
     * 监听状态必须是可观测的：挂不上就说挂不上，别一边失败一边打「已监听」。
     *
     * 以前 ensureWatch 无返回值、也不接 watchAsync 的 future，注册失败（名额耗尽、权限被拒、
     * 目录刚好被移走）和事件循环中途死亡全都静默——用户在 Finder 里的改动从此不再同步，
     * 日志里却看不出任何异常。测试锁住新契约：ensureWatch 的返回值与 isWatching 都可信。
     */
    @Test
    void ensureWatchReportsWhetherItActuallyWatches(@TempDir Path dir) {
        LocalRootWatchService svc = new LocalRootWatchService(
                mock(com.checkba.repository.ProjectRepository.class), mock(LocalProjectService.class),
                mock(LocalProjectFileChangeService.class));
        try {
            assertFalse(svc.ensureWatch(1L, dir.resolve("并不存在的目录").toString()),
                    "目录不可达时不能自称在监听");
            assertFalse(svc.isWatching(1L));

            assertTrue(svc.ensureWatch(2L, dir.toString()), "正常目录应挂载成功");
            assertTrue(svc.isWatching(2L));
            assertTrue(svc.ensureWatch(2L, dir.toString()), "幂等：重复挂载仍报在监听");

            svc.stopWatch(2L);
            assertFalse(svc.isWatching(2L), "停掉之后不能还报在监听");
        } finally {
            svc.shutdown();
        }
    }

    /**
     * BUG-06（v0.49.0 真机批次 H，dev-board#903 现场）：系统「选择文件夹」对话框浏览到一个
     * 已跟踪的本地项目目录时，macOS Finder 视图会在目录里落一个 {@code .DS_Store}；监听器
     * 此前对任何文件系统事件都无差别排一次全量对账，哪怕改动的只是这类从不进文件树的噪声
     * 条目（{@link LocalProjectService#isIgnoredEntryName}），造成"只是路过看了一眼就被
     * 写脏"的静默副作用。listener 现在按同一份口径先过滤一次。
     */
    @Test
    void noiseOnlyChangesDoNotTriggerReconcile(@TempDir Path dir) throws Exception {
        com.checkba.repository.ProjectRepository repo = mock(com.checkba.repository.ProjectRepository.class);
        LocalProjectService projectService = mock(LocalProjectService.class);
        org.mockito.Mockito.when(projectService.reconcileProject(1L))
                .thenReturn(new LocalProjectService.ReconcileResult(0, false, false, 0, false));
        LocalRootWatchService svc = new LocalRootWatchService(repo, projectService, mock(LocalProjectFileChangeService.class));
        try {
            assertTrue(svc.ensureWatch(1L, dir.toString()));

            // 只落一个 .DS_Store：不该触发任何对账
            Files.writeString(dir.resolve(".DS_Store"), "noise");
            Thread.sleep(LocalRootWatchService.DEBOUNCE_MILLIS + 700);
            verify(projectService, never()).reconcileProject(1L);

            // 真实文档改动仍然要触发对账（不能把过滤做过头）
            Files.writeString(dir.resolve("起诉状.docx"), "real change");
            verify(projectService, timeout(LocalRootWatchService.DEBOUNCE_MILLIS + 2000).atLeastOnce())
                    .reconcileProject(1L);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void fileEventJoinsExitScopeBeforeDebouncedReconcile(@TempDir Path dir) throws Exception {
        var sessions = mock(WorkSessionService.class);
        LocalRootWatchService svc = new LocalRootWatchService(mock(com.checkba.repository.ProjectRepository.class),
                mock(LocalProjectService.class), mock(LocalProjectFileChangeService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "workSessionService", sessions);
        try {
            assertTrue(svc.ensureWatch(7L, dir.toString()));
            Files.writeString(dir.resolve("note.txt"), "changed");
            // One write can arrive as CREATE + MODIFY (two events, both mark the session), so wait
            // for at least one instead of exactly one (Q34: TooManyActualInvocations on CI).
            verify(sessions, timeout(2000).atLeastOnce()).markSessionChanged(7L);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void burstFileEventsRemainBoundedUnderMaxDebounceAndFastWatcherConfig() throws Exception {
        assertTrue(LocalRootWatchService.DEBOUNCE_MILLIS <= 300,
                "DEBOUNCE_MILLIS should stay <= 300ms for <= 1.5s post-drop UX feedback");
        assertTrue(LocalRootWatchService.MAX_DEBOUNCE_MILLIS <= 600,
                "MAX_DEBOUNCE_MILLIS should bound Finder metadata bursts <= 600ms");
        assertTrue(LocalRootWatchService.MAC_FSEVENTS_LATENCY_SECONDS <= 0.15,
                "macOS FSEvents latency should stay <= 0.15s");

        var projectService = mock(LocalProjectService.class);
        var changes = mock(LocalProjectFileChangeService.class);
        var notified = new CountDownLatch(1);
        when(projectService.reconcileProject(9L))
                .thenReturn(new LocalProjectService.ReconcileResult(1, false, false, 0, false));
        org.mockito.Mockito.doAnswer(inv -> {
            notified.countDown();
            return null;
        }).when(changes).filesChanged(9L);

        var svc = new LocalRootWatchService(mock(com.checkba.repository.ProjectRepository.class), projectService, changes);
        try {
            long startMs = System.currentTimeMillis();
            // Simulate continuous Finder xattr/metadata writes every 120ms; without MAX_DEBOUNCE_MILLIS cap this would keep resetting DEBOUNCE_MILLIS
            for (int i = 0; i < 4; i++) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(svc, "scheduleReconcile", 9L);
                Thread.sleep(120);
            }
            assertTrue(notified.await(900, TimeUnit.MILLISECONDS),
                    "Reconcile + SSE filesChanged notification must not starve under burst events");
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(elapsedMs < 1100, "Burst detection-to-SSE latency must remain < 1100ms, got " + elapsedMs + "ms");
        } finally {
            svc.shutdown();
        }
    }
}
