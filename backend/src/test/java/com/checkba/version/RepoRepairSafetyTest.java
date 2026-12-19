// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static com.checkba.version.RepoStateRepairTest.snapshot;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * dev-board#2536 review of PR 2430: data safety of the repair. Each test failed on 88cab2ba4.
 */
class RepoRepairSafetyTest {

    private static final long ID = 41L;

    /** (1) An index init did not write in this call is never deleted, even when init fails. */
    @Test
    void aFailedInitNeverDeletesAnIndexItDidNotWrite(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-41");
        Path git = rig.repo.gitDir(ID);
        try (Repository r = raw(rig)) {
            r.create(true);
            DirCache empty = r.lockDirCache();   // a valid, empty index: still "empty", but not ours to delete
            empty.write();
            empty.commit();
        }
        byte[] index = Files.readAllBytes(git.resolve("index"));
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID));
        Files.createDirectories(rig.repo.workTree(ID).getParent());
        Files.writeString(rig.repo.workTree(ID), "the project folder is a file: init fails before staging");

        assertThrows(VersionException.class, () -> rig.repo.init(ID, "陆知微", "x@example.test"));

        assertTrue(Files.exists(git.resolve("index")), "the index was not ours to delete");
        assertArrayEquals(index, Files.readAllBytes(git.resolve("index")));
    }

    /** (2) Another project's empty repository is refused before anything is written, in the folder or the repo. */
    @Test
    void aRefusedForeignRepositoryGetsNothingWritten(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path config = rig.repo.gitDir(ID).resolve("config");
        Files.writeString(config, Files.readString(config) + "[awd]\n\tprojectUid = uid-someone-else\n");
        Map<String, String> repoBefore = snapshot(rig.repo.gitDir(ID));
        Map<String, String> folderBefore = snapshot(rig.repo.workTree(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        assertThrows(VersionException.class, () -> rig.sessions.enableVersionRecording(ID, "陆知微", "x@example.test"));

        assertFalse(Files.exists(rig.repo.workTree(ID).resolve(".awd")), "no tree.json for a refused repository");
        assertEquals(folderBefore, snapshot(rig.repo.workTree(ID)));
        assertEquals(repoBefore, snapshot(rig.repo.gitDir(ID)));
    }

    /** (3) The team server's repository waiting for the first push never gets a commit, not even via endSession. */
    @Test
    void endSessionNeverCommitsIntoTheRepositoryWaitingForTheFirstPush(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        rig.repo.initEmptyForReceive(ID);

        assertThrows(RuntimeException.class, () -> rig.sessions.endSession(ID, 9100L, "陆知微", "first"));
        assertThrows(VersionException.class, () -> rig.repo.init(ID, "陆知微", "x@example.test"));

        assertFalse(rig.repo.isInitialized(ID), "no commit of its own: the sharer's first push needs an empty repo");
        assertEquals(RepoState.Kind.AWAITING_FIRST_PUSH, rig.repo.repoState(ID));
    }

    /** (4) A crash while completing left our own HEAD write behind: recognised by its exact name and finished. */
    @Test
    void ourOwnLeftoverHeadWriteIsFinished(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = rig.repo.gitDir(ID);
        try (Repository r = raw(rig)) { r.create(true); }
        Files.delete(git.resolve("HEAD"));
        Files.writeString(git.resolve("HEAD.awd-repair"), "ref: refs/heads/master\n");

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertTrue(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(git.resolve("HEAD.awd-repair")));
    }

    /** (4) Same for our config write. */
    @Test
    void ourOwnLeftoverConfigWriteIsFinished(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = rig.repo.gitDir(ID);
        try (Repository r = raw(rig)) { r.create(true); }
        Files.writeString(git.resolve("config.awd-repair"), Files.readString(git.resolve("config")) + "\trepositoryformatversion = 0\n");

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertTrue(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(git.resolve("config.awd-repair")));
    }

    /** (5) prepare-remote surfaces a repository it must not touch instead of answering true/false. */
    @Test
    void prepareRemoteRefusesARepositoryItMustNotTouch(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path git = rig.repo.gitDir(ID);
        Files.writeString(git.resolve("refs/tags/v1"), "0123456789abcdef0123456789abcdef01234567\n");
        Files.createDirectories(rig.repo.workTree(ID).resolve(".awd"));
        Files.writeString(rig.repo.workTree(ID).resolve(".awd/tree.json"), "{}");
        Map<String, String> before = snapshot(git);

        assertThrows(VersionException.class, () -> rig.sessions.prepareRemoteRepository(ID, 9100L, "陆知微"));

        assertEquals(before, snapshot(git));
        assertTrue(Files.exists(rig.repo.workTree(ID).resolve(".awd/tree.json")));
    }

    /** (5) Same when the repository directory has a ref but no objects/ directory. */
    @Test
    void prepareRemoteRefusesARefOnlyDirectory(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        Path git = Files.createDirectories(rig.repo.gitDir(ID).resolve("refs/tags")).getParent().getParent();
        Files.writeString(git.resolve("refs/tags/v1"), "0123456789abcdef0123456789abcdef01234567\n");
        Files.createDirectories(rig.repo.workTree(ID).resolve(".awd"));
        Files.writeString(rig.repo.workTree(ID).resolve(".awd/tree.json"), "{}");
        Map<String, String> before = snapshot(git);

        assertThrows(VersionException.class, () -> rig.sessions.prepareRemoteRepository(ID, 9100L, "陆知微"));

        assertEquals(before, snapshot(git));
        assertTrue(Files.exists(rig.repo.workTree(ID).resolve(".awd/tree.json")));
    }

    /** Retries are bounded: a repository that keeps failing is not attempted on every request. */
    @Test
    void repeatedRequestsDoNotHammerAFailingRepair(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = withFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Path config = rig.repo.gitDir(ID).resolve("config");
        Files.writeString(config, Files.readString(config) + "[awd]\n\tprojectUid = uid-someone-else\n");
        WorkSessionService sessions = spy(rig.sessions);
        VersionLifecycleService lifecycle = rig.lifecycleOver(sessions);

        for (int i = 0; i < 20; i++) {
            lifecycle.onAutoEnableRequest(new WorkSessionService.AutoEnableRequest(ID, 9100L, "陆知微"));
        }

        verify(sessions, atMost(1)).enableVersionRecording(anyLong(), any(), any());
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
