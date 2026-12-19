// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2536 review of PR 2430: the first commit is staged into our own file, our leftovers are finished,
 * and automatic retries are bounded and visible.
 */
class RepoRepairBoundsTest {

    private static final long ID = 41L;

    @Test
    void theRealIndexIsNotWrittenBeforeTheMainBranchExists(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = rig.repo.gitDir(ID);
        boolean[] seen = new boolean[2];
        rig.repo.setAfterStagingForTest(() -> {
            seen[0] = Files.exists(git.resolve("index"));
            seen[1] = Files.exists(git.resolve(RepoState.REPAIR_INDEX));
        });

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertFalse(seen[0], "no real index while staging");
        assertTrue(seen[1], "staged into our own file");
        assertTrue(rig.repo.isInitialized(ID));
        assertTrue(Files.exists(git.resolve("index")), "the index is in place after the commit");
        assertFalse(Files.exists(git.resolve(RepoState.REPAIR_INDEX)));
        assertTrue(rig.repo.pendingChanges(ID).isEmpty(), "the placed index matches the first version");
    }

    @Test
    void aFailureAfterStagingRemovesOnlyOurStagingAndTheRetryCompletes(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = rig.repo.gitDir(ID);
        rig.repo.setAfterStagingForTest(() -> { throw new IllegalStateException("disk full"); });

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertFalse(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(git.resolve(RepoState.REPAIR_INDEX)));
        assertFalse(Files.exists(git.resolve("index")));
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID), "still completable");

        rig.repo.setAfterStagingForTest(null);
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        assertTrue(rig.repo.isInitialized(ID));
    }

    /** A crash between the first commit and placing its index: the next open finishes it. */
    @Test
    void aCrashBeforeTheIndexWasPlacedIsFinishedOnOpen(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        Path git = rig.repo.gitDir(ID);
        Files.move(git.resolve("index"), git.resolve(RepoState.REPAIR_INDEX));

        assertTrue(rig.repo.pendingChanges(ID).isEmpty());

        assertTrue(Files.exists(git.resolve("index")));
        assertFalse(Files.exists(git.resolve(RepoState.REPAIR_INDEX)));
    }

    @Test
    void aLeftoverWithOtherContentIsNotOurs(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Files.writeString(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_HEAD), "ref: refs/heads/main\n");
        assertEquals(RepoState.Kind.INCOMPLETE_UNSAFE, rig.repo.repoState(ID));
        Files.delete(rig.repo.gitDir(ID).resolve(RepoState.REPAIR_HEAD));
        Files.writeString(rig.repo.gitDir(ID).resolve("HEAD12345.tmp"), "ref: refs/heads/master\n");
        assertEquals(RepoState.Kind.INCOMPLETE_UNSAFE, rig.repo.repoState(ID), "only our exact names are ours");
    }

    @Test
    void aYoungStagingLockMeansWaitAnOldOneIsOurCrash(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = rig.repo.gitDir(ID);
        try (Repository r = raw(rig)) { r.create(true); }
        Path lock = git.resolve(RepoState.REPAIR_INDEX_LOCK);
        Files.writeString(lock, "");
        Files.writeString(git.resolve(RepoState.REPAIR_INDEX), "");   // a crash before JGit wrote it: empty, ours
        assertEquals(RepoState.Kind.INCOMPLETE_UNSAFE, rig.repo.repoState(ID), "a repair may be running");

        Files.setLastModifiedTime(lock, FileTime.from(Instant.now().minusSeconds(600)));
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertTrue(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(lock));
    }

    @Test
    void automaticAttemptsStopAfterFiveUntilTheRepositoryChanges(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path config = rig.repo.gitDir(ID).resolve("config");
        String clean = Files.readString(config);
        Files.writeString(config, clean + "[awd]\n\tprojectUid = uid-someone-else\n");
        AtomicLong now = new AtomicLong(1_000_000);
        rig.lifecycle.setClockForTest(now::get);

        for (int i = 0; i < 40; i++) {
            rig.lifecycle.requestRepair(ID, 9100L);
            now.addAndGet(10 * 60_000);   // ten minutes between status reads, about seven hours in all
        }
        assertEquals(VersionLifecycleService.MAX_AUTOMATIC_ATTEMPTS, rig.lifecycle.attemptForTest(ID).failures(),
                "five attempts, then left alone");
        assertEquals("REPAIR_FAILED", rig.lifecycle.requestRepair(ID, 9100L), "the versions view says why");

        Files.writeString(config, clean);   // someone fixed it
        now.addAndGet(VersionLifecycleService.RECHECK_MILLIS + 1);
        rig.lifecycle.requestRepair(ID, 9100L);

        assertTrue(rig.repo.isInitialized(ID));
        assertNull(rig.lifecycle.attemptForTest(ID));
        assertNull(rig.lifecycle.requestRepair(ID, 9100L));
    }

    @Test
    void turningItOnByHandStartsAfresh(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path repos = Files.createDirectories(rig.repo.gitDir(ID).getParent());
        Files.setPosixFilePermissions(repos, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        } finally {
            Files.setPosixFilePermissions(repos, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertEquals(1, rig.lifecycle.attemptForTest(ID).failures());

        rig.lifecycle.clearOptOut(ID);

        assertNull(rig.lifecycle.attemptForTest(ID));
    }

    @Test
    void endSessionOnTheRepositoryWaitingForTheFirstPushSaysWhy(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        rig.repo.initEmptyForReceive(ID);
        VersionException refused = assertThrows(VersionException.class, () -> rig.repo.init(ID, "陆知微", "x@example.test"));
        assertTrue(refused.isUserFacing());
    }

    private static VersionTestRig withFile(Path tmp) throws IOException {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-41");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.txt"), "初稿");
        return rig;
    }

    private static Repository raw(VersionTestRig rig) throws IOException {
        return new FileRepositoryBuilder().setGitDir(rig.repo.gitDir(ID).toFile())
                .setWorkTree(rig.repo.workTree(ID).toFile()).build();
    }
}
