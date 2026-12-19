// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Follow-ups from the third review of PR 2430 (dev-board#2543) + concurrent backoff enforcement under the
 * repository lock (fixing master CI LocalFolderImportBaselineTest.datalessFilesDeferBaselineWithoutBlockingFolderOpen):
 * <ul>
 *   <li>A refusal after "our young staging lock may heal" must not leave the versions view on CHECKING.</li>
 *   <li>A failed repair write is cleaned up only after its channel closed.</li>
 *   <li>A concurrent import baseline or queued auto-enable waiting on the repository lock honors the backoff
 *       recorded by the attempt that just failed, instead of double-attempting in the same folder open.</li>
 * </ul>
 */
class RepoRepairFollowupsTest {

    private static final long ID = 43L;

    // ---------- 1. no CHECKING forever after a refusal ----------

    /** The review's sequence: young lock, then the folder is refused as too large once the lock has aged. */
    @Test
    void aTooLargeFolderRefusedAfterTheLockAgedIsNotLeftChecking(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withYoungStagingLock(tmp);
        Clock clock = new Clock(rig);
        assertEquals("CHECKING", rig.lifecycle.requestRepair(ID, 9100L));

        rig.lifecycle.setGuardrailForTest(1, 0);   // this folder is over the limit
        lockAged(rig, clock);
        rig.lifecycle.requestRepair(ID, 9100L);    // the re-check runs and is refused

        assertFalse(rig.repo.isInitialized(ID));
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "not CHECKING once refused");
        clock.now += VersionLifecycleService.RECHECK_MILLIS;
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "nor later");
    }

    /** Refusal via coreBaselinePolicy clears stale CHECKING immediately without waiting for another queued check. */
    @Test
    void aCoreBaselineRefusalClearsStaleCheckingImmediately(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withYoungStagingLock(tmp);
        Clock clock = new Clock(rig);
        assertEquals("CHECKING", rig.lifecycle.requestRepair(ID, 9100L));

        rig.lifecycle.setGuardrailForTest(1, 0);
        assertEquals("GUARDRAIL", rig.lifecycle.coreBaselinePolicy(rig.project, 9100L, java.util.Map.of()).skipReason());

        assertFalse(rig.repo.isInitialized(ID));
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "not CHECKING once core-baseline refused the folder");
        clock.now += VersionLifecycleService.RECHECK_MILLIS;
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "nor later");
    }

    /** A check queued before another path refused the folder as too large. */
    @Test
    void aCheckQueuedBeforeTheRefusalIsNotLeftChecking(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withYoungStagingLock(tmp);
        Clock clock = new Clock(rig);
        assertEquals("CHECKING", rig.lifecycle.requestRepair(ID, 9100L));

        rig.lifecycle.setGuardrailForTest(1, 0);
        lockAged(rig, clock);
        assertEquals("GUARDRAIL", rig.lifecycle.coreBaselinePolicy(rig.project, 9100L, java.util.Map.of()).skipReason());
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");   // ... then the check that was already queued runs

        assertFalse(rig.repo.isInitialized(ID));
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "not CHECKING once refused");
    }

    /** A loose-files workspace is never enabled automatically: not CHECKING either, and no re-check on every read. */
    @Test
    void aLooseFilesWorkspaceIsNotLeftChecking(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withYoungStagingLock(tmp);
        Clock clock = new Clock(rig);
        assertEquals("CHECKING", rig.lifecycle.requestRepair(ID, 9100L));

        rig.project.setProjectType(Project.LOOSE_FILES);
        lockAged(rig, clock);
        rig.lifecycle.requestRepair(ID, 9100L);

        assertFalse(rig.repo.isInitialized(ID));
        assertNull(rig.lifecycle.requestRepair(ID, 9100L), "not CHECKING");
        VersionLifecycleService.Attempt a = rig.lifecycle.attemptForTest(ID);
        assertNotNull(a, "recorded, so a status read does not queue a new check each time");
        assertFalse(a.repairRunning());
    }

    // ---------- 2. a failed repair write: the channel is closed before the cleanup delete ----------

    @Test
    void aFailedRepairWriteIsDeletedAfterItsChannelClosedAndTheErrorSurfaces(@TempDir Path git) throws Exception {
        Files.writeString(git.resolve("HEAD"), "original\n");
        IOException diskFull = new IOException("No space left on device");
        AtomicReference<FileChannel> open = new AtomicReference<>();
        AtomicBoolean openAtDelete = new AtomicBoolean(true);

        IOException thrown = assertThrows(IOException.class, () -> ProjectRepoService.replaceThrough(
                git, RepoState.REPAIR_HEAD, "HEAD", "ref: refs/heads/master\n",
                (channel, bytes) -> {
                    open.set(channel);
                    channel.write(bytes.limit(4));   // a few bytes land, then the disk is full
                    throw diskFull;
                },
                path -> {
                    openAtDelete.set(open.get().isOpen());   // Windows refuses to delete a file still open
                    Files.deleteIfExists(path);
                }));

        assertSame(diskFull, thrown, "the original error surfaces");
        assertFalse(openAtDelete.get(), "the channel is closed before the delete");
        assertFalse(Files.exists(git.resolve(RepoState.REPAIR_HEAD)), "no truncated file of ours is left");
        assertEquals("original\n", Files.readString(git.resolve("HEAD")), "the target is untouched");
    }

    /** A cleanup that fails too does not hide the original error. */
    @Test
    void aFailedCleanupDoesNotHideTheOriginalError(@TempDir Path git) throws Exception {
        IOException diskFull = new IOException("No space left on device");
        IOException refused = new IOException("The process cannot access the file");

        IOException thrown = assertThrows(IOException.class, () -> ProjectRepoService.replaceThrough(
                git, RepoState.REPAIR_HEAD, "HEAD", "ref: refs/heads/master\n",
                (channel, bytes) -> { throw diskFull; },
                path -> { throw refused; }));

        assertSame(diskFull, thrown);
        assertSame(refused, thrown.getSuppressed()[0]);
    }

    /** A leftover we did not just create is not deleted when it blocks the write. */
    @Test
    void anExistingFileInTheWayIsNotDeleted(@TempDir Path git) throws Exception {
        Files.writeString(git.resolve(RepoState.REPAIR_HEAD), "someone's\n");

        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> ProjectRepoService.replaceThrough(
                git, RepoState.REPAIR_HEAD, "HEAD", "ref: refs/heads/master\n",
                (channel, bytes) -> { while (bytes.hasRemaining()) channel.write(bytes); },
                Files::deleteIfExists));

        assertEquals("someone's\n", Files.readString(git.resolve(RepoState.REPAIR_HEAD)));
    }

    // ---------- 3. concurrent backoff race under the repository lock ----------

    /**
     * Exact master CI failure on 08713cef6: an async AutoEnableRequest enters the repository lock first while
     * openLocalFolder's synchronous autoEnableAfterLocalImport passes its pre-lock check and blocks on the lock.
     * When the first attempt fails on dataless iCloud files and records backoff, the waiting baseline must honor
     * that backoff inside the lock instead of invoking requireLocalBytes a second time.
     */
    @Test
    void aConcurrentImportBaselineHonorsBackoffRecordedWhileWaitingForTheRepoLock(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-43");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.docx"), "x");

        AtomicInteger materializerCalls = new AtomicInteger();
        CountDownLatch firstInsideLock = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        ICloudFileMaterializer materializer = mock(ICloudFileMaterializer.class);
        doAnswer(inv -> {
            if (materializerCalls.incrementAndGet() == 1) {
                firstInsideLock.countDown();
                waitUntilBlockedOnLock(waiter.get());
            }
            throw VersionException.userFacing("iCloud files are still downloading");
        }).when(materializer).requireLocalBytes(any());
        rig.repo.setICloudFileMaterializerForTest(materializer);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            VersionLifecycleService lifecycle = rig.lifecycleOver(rig.sessions, r -> pool.execute(() -> {
                try { r.run(); } catch (Throwable t) { firstFailure.set(t); }
            }));
            Thread baselineThread = new Thread(() -> lifecycle.autoEnableAfterLocalImport(ID, 9100L), "import-baseline");
            waiter.set(baselineThread);

            lifecycle.onAutoEnableRequest(new WorkSessionService.AutoEnableRequest(ID, 9100L, "陆知微", "zh-CN"));
            assertTrue(firstInsideLock.await(5, TimeUnit.SECONDS), "async attempt should reach stageAll inside repoLock");
            baselineThread.start();
            baselineThread.join(5_000);
            assertFalse(baselineThread.isAlive(), "baseline thread should finish");
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "async task should finish");
            assertNull(firstFailure.get(), () -> "unexpected failure in async task: " + firstFailure.get());

            assertEquals(1, materializerCalls.get(), "waiting baseline must not re-attempt during recorded backoff");
            assertNotNull(lifecycle.attemptForTest(ID));
            assertEquals(1, lifecycle.attemptForTest(ID).failures());
            assertFalse(rig.repo.isInitialized(ID));
        } finally {
            pool.shutdownNow();
            rig.repo.setICloudFileMaterializerForTest(new ICloudFileMaterializer());
        }
    }

    /**
     * Mirror direction: autoEnableAfterLocalImport holds the repository lock while an already-queued async task
     * passes its pre-lock check and blocks on the lock; once the baseline fails and records backoff, the queued
     * task must return immediately on acquiring the lock.
     */
    @Test
    void aQueuedAutoEnableHonorsBackoffRecordedByImportBaselineWhileWaitingForTheRepoLock(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-43");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.docx"), "x");

        AtomicInteger materializerCalls = new AtomicInteger();
        CountDownLatch firstInsideLock = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();

        ICloudFileMaterializer materializer = mock(ICloudFileMaterializer.class);
        doAnswer(inv -> {
            if (materializerCalls.incrementAndGet() == 1) {
                firstInsideLock.countDown();
                waitUntilBlockedOnLock(waiter.get());
            }
            throw VersionException.userFacing("iCloud files are still downloading");
        }).when(materializer).requireLocalBytes(any());
        rig.repo.setICloudFileMaterializerForTest(materializer);

        try {
            ArrayDeque<Runnable> queued = new ArrayDeque<>();
            VersionLifecycleService lifecycle = rig.lifecycleOver(rig.sessions, queued::add);
            lifecycle.onAutoEnableRequest(new WorkSessionService.AutoEnableRequest(ID, 9100L, "陆知微", "zh-CN"));
            Runnable asyncTask = queued.poll();
            assertNotNull(asyncTask);

            Thread asyncThread = new Thread(asyncTask, "queued-auto-enable");
            waiter.set(asyncThread);
            Thread baselineThread = new Thread(() -> lifecycle.autoEnableAfterLocalImport(ID, 9100L), "import-baseline");
            baselineThread.start();
            assertTrue(firstInsideLock.await(5, TimeUnit.SECONDS), "baseline should reach stageAll inside repoLock");
            asyncThread.start();

            baselineThread.join(5_000);
            asyncThread.join(5_000);
            assertFalse(baselineThread.isAlive());
            assertFalse(asyncThread.isAlive());

            assertEquals(1, materializerCalls.get(), "queued async task must not re-attempt during recorded backoff");
            assertNotNull(lifecycle.attemptForTest(ID));
            assertEquals(1, lifecycle.attemptForTest(ID).failures());
            assertFalse(rig.repo.isInitialized(ID));
        } finally {
            rig.repo.setICloudFileMaterializerForTest(new ICloudFileMaterializer());
        }
    }

    // ---------- helpers ----------

    private static void waitUntilBlockedOnLock(Thread waiter) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (waiter.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.WAITING, waiter.getState(), "second thread should be parked on the repository lock");
    }

    private static final class Clock {
        long now = System.currentTimeMillis();

        Clock(VersionTestRig rig) {
            rig.lifecycle.setClockForTest(() -> now);
        }
    }

    private static VersionTestRig withYoungStagingLock(Path tmp) throws IOException {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-43");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.txt"), "初稿");
        try (Repository r = new FileRepositoryBuilder().setGitDir(rig.repo.gitDir(ID).toFile())
                .setWorkTree(rig.repo.workTree(ID).toFile()).build()) {
            r.create(true);
        }
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_INDEX_LOCK), "");
        return rig;
    }

    private static void lockAged(VersionTestRig rig, Clock clock) throws IOException {
        Files.setLastModifiedTime(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_INDEX_LOCK),
                FileTime.from(Instant.now().minusSeconds(600)));
        clock.now += RepoState.STALE_LOCK_AGE.toMillis() + 1_000;
    }
}
