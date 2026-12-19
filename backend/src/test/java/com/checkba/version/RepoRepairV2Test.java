// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static com.checkba.version.RepoStateRepairTest.snapshot;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2536, second review of PR 2430 (at 5a12e6f83): ownership without objects/, the content rule for our
 * leftover files, the retry bound after a failure past the layout step, and what the versions view is told.
 * Each test failed on 5a12e6f83.
 */
class RepoRepairV2Test {

    private static final long ID = 41L;

    // ---------- 1. ownership ----------

    /** 1a: config stamped by another project, no objects/ yet: refused, config untouched. */
    @Test
    void aForeignStampWithoutObjectsIsRefused(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = Files.createDirectories(rig.repo.gitDir(ID));
        Files.writeString(git.resolve("config"), "[awd]\n\tprojectUid = uid-someone-else\n");
        Map<String, String> before = snapshot(git);

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        assertThrows(VersionException.class, () -> rig.repo.init(ID, "陆知微", "x@example.test"));

        assertFalse(rig.repo.isInitialized(ID));
        assertEquals(before, snapshot(git), "another project's config is not overwritten");
        assertFalse(Files.exists(rig.repo.workTree(ID).resolve(".awd")));
    }

    /** 1b: prepare-remote checks ownership before it deletes anything in the folder. */
    @Test
    void prepareRemoteOnAForeignEmptyRepositoryDeletesNothing(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path config = rig.repo.gitDir(ID).resolve("config");
        Files.writeString(config, Files.readString(config) + "[awd]\n\tprojectUid = uid-someone-else\n");
        Files.createDirectories(rig.repo.workTree(ID).resolve(".awd"));
        Files.writeString(rig.repo.workTree(ID).resolve(".awd/tree.json"), "{}");
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        assertThrows(VersionException.class, () -> rig.sessions.prepareRemoteRepository(ID, 9100L, "陆知微"));

        assertTrue(Files.exists(rig.repo.workTree(ID).resolve(".awd/tree.json")), "nothing deleted in the folder");
        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
    }

    // ---------- 2. our leftovers: empty or complete and valid, else not ours ----------

    @Test
    void anEmptyHeadLeftoverIsOursAndRedone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMadeWithoutHead(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_HEAD), "");

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertTrue(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_HEAD)));
    }

    @Test
    void aShortHeadLeftoverIsNotOurs(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMadeWithoutHead(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_HEAD), "ref: refs/heads/mas");
        assertUntouched(rig);
    }

    @Test
    void anUnrelatedIniNamedLikeOurConfigIsNotOurs(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMadeWithoutHead(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_CONFIG), "[lawyer]\n\tnote = do not delete\n");
        assertUntouched(rig);
    }

    @Test
    void anEmptyConfigLeftoverIsOurs(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMadeWithoutHead(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_CONFIG), "");

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertTrue(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_CONFIG)));
    }

    @Test
    void arbitraryTextNamedLikeOurStagingIsNotOurs(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMadeWithoutHead(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_INDEX), "NOT A DIRCACHE - ARBITRARY CONTENT");
        assertUntouched(rig);
    }

    /** finishStagedIndex: never under someone's index.lock. */
    @Test
    void theStagedIndexIsNotPlacedWhileIndexLockIsHeld(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = enabled(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.move(git.resolve("index"), git.resolve(RepoState.REPAIR_INDEX));
        Files.writeString(git.resolve("index.lock"), "");

        rig.repo.resolveRef(ID, "HEAD");   // open()

        assertFalse(Files.exists(git.resolve("index")));
        assertTrue(Files.exists(git.resolve(RepoState.REPAIR_INDEX)));
        Files.delete(git.resolve("index.lock"));
        rig.repo.resolveRef(ID, "HEAD");
        assertTrue(Files.exists(git.resolve("index")), "placed once the lock is gone");
    }

    /** finishStagedIndex: an unreadable staging file is never moved over the index. */
    @Test
    void anUnreadableStagingFileIsNeverPlaced(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = enabled(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.delete(git.resolve("index"));
        Files.writeString(git.resolve(RepoState.REPAIR_INDEX), "NOT A DIRCACHE");

        rig.repo.resolveRef(ID, "HEAD");

        assertFalse(Files.exists(git.resolve("index")));
        assertEquals("NOT A DIRCACHE", Files.readString(git.resolve(RepoState.REPAIR_INDEX)), "left in place");
    }

    /** An empty leftover is only ever deleted, never moved over the index. */
    @Test
    void anEmptyStagingFileIsDeletedNotPlaced(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = enabled(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.delete(git.resolve("index"));
        Files.writeString(git.resolve(RepoState.REPAIR_INDEX), "");

        rig.repo.resolveRef(ID, "HEAD");

        assertFalse(Files.exists(git.resolve("index")));
        assertFalse(Files.exists(git.resolve(RepoState.REPAIR_INDEX)));
    }

    // ---------- 3. the retry bound holds for a failure after the layout step ----------

    @Test
    void aFailureAfterTheLayoutStepBacksOffAndStopsAtFive(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        rig.repo.setAfterStagingForTest(() -> { throw new IllegalStateException("disk full"); });
        AtomicLong now = new AtomicLong(1_000_000);
        rig.lifecycle.setClockForTest(now::get);

        List<Long> waits = new ArrayList<>();
        for (int i = 0; i < 10; i++) {   // each retry as soon as it is allowed
            rig.lifecycle.onAutoEnableRequest(new WorkSessionService.AutoEnableRequest(ID, 9100L, "陆知微"));
            VersionLifecycleService.Attempt a = rig.lifecycle.attemptForTest(ID);
            if (a.failures() > waits.size()) waits.add(a.nextAt() - now.get());
            now.set(a.nextAt());
        }

        assertEquals(List.of(30_000L, 60_000L, 120_000L, 240_000L, VersionLifecycleService.RECHECK_MILLIS), waits);
        assertEquals(5, rig.lifecycle.attemptForTest(ID).failures(), "stops at five");
        assertEquals("REPAIR_FAILED", rig.lifecycle.requestRepair(ID, 9100L));
    }

    // ---------- 4. what the versions view is told ----------

    /** 4a: production's executor is asynchronous; the first status read says the check is still running. */
    @Test
    void theFirstStatusReadSaysTheCheckIsRunningThenUnsafe(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = unsafe(tmp);
        ArrayDeque<Runnable> queued = new ArrayDeque<>();
        VersionLifecycleService lifecycle = rig.lifecycleOver(rig.sessions, queued::add);

        assertEquals("CHECKING", lifecycle.requestRepair(ID, 9100L), "no turn-on prompt while the check runs");
        while (!queued.isEmpty()) queued.poll().run();
        assertEquals("UNSAFE", lifecycle.requestRepair(ID, 9100L));
    }

    /** 4b: with auto-enable off the state is still inspected and reported, and nothing is enabled. */
    @Test
    void withAutoEnableOffAnUnsafeRepositoryIsStillReported(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = unsafe(tmp);
        ReflectionTestUtils.setField(rig.lifecycle, "autoEnable", false);
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        rig.lifecycle.requestRepair(ID, 9100L);

        assertEquals("UNSAFE", rig.lifecycle.requestRepair(ID, 9100L));
        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
    }

    /** 4c: our own young staging lock heals itself; no "contact support" meanwhile, re-checked at five minutes. */
    @Test
    void ourYoungStagingLockIsNotReportedUnsafeAndIsRecheckedWhenItAges(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path lock = rig.repo.gitDir(ID).resolve(RepoState.REPAIR_INDEX_LOCK);
        Files.writeString(lock, "");
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        rig.lifecycle.setClockForTest(now::get);

        assertNotEquals("UNSAFE", rig.lifecycle.requestRepair(ID, 9100L));

        Files.setLastModifiedTime(lock, FileTime.from(Instant.now().minusSeconds(600)));   // the lock aged
        now.addAndGet(RepoState.STALE_LOCK_AGE.toMillis() + 1_000);
        rig.lifecycle.requestRepair(ID, 9100L);

        assertTrue(rig.repo.isInitialized(ID), "re-checked when the lock reached five minutes, not after thirty");
    }

    // ---------- helpers ----------

    private static VersionTestRig withFile(Path tmp) throws IOException {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-41");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.txt"), "初稿");
        return rig;
    }

    private static VersionTestRig enabled(Path tmp) throws IOException {
        VersionTestRig rig = withFile(tmp);
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        assertTrue(rig.repo.isInitialized(ID));
        return rig;
    }

    private static VersionTestRig halfMadeWithoutHead(Path tmp) throws IOException {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Files.delete(rig.repo.gitDir(ID).resolve("HEAD"));
        return rig;
    }

    private static VersionTestRig unsafe(Path tmp) throws IOException {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Files.writeString(rig.repo.gitDir(ID).resolve("refs/tags/v1"), "0123456789abcdef0123456789abcdef01234567\n");
        return rig;
    }

    private static void assertUntouched(VersionTestRig rig) throws Exception {
        Path git = rig.repo.gitDir(ID);
        assertEquals(RepoState.Kind.INCOMPLETE_UNSAFE, rig.repo.repoState(ID));
        Map<String, String> before = snapshot(git);
        byte[] folderFile = Files.readAllBytes(rig.repo.workTree(ID).resolve("合同.txt"));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertEquals(before, snapshot(git));
        assertFalse(rig.repo.isInitialized(ID));
        assertArrayEquals(folderFile, Files.readAllBytes(rig.repo.workTree(ID).resolve("合同.txt")));
    }

    private static Repository raw(VersionTestRig rig) throws IOException {
        return new FileRepositoryBuilder().setGitDir(rig.repo.gitDir(ID).toFile())
                .setWorkTree(rig.repo.workTree(ID).toFile()).build();
    }
}
