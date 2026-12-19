// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2536: every state a project's version repository can be in, and what auto-enable (and the next
 * open of the project) does with it.
 *
 * <p>Layout: the repository is {@code {storage}/repos/project-{id}.git}; the project folder is
 * {@code {storage}/projects/{id}} (managed) or the user's own folder (local-folder project). The two are separate
 * paths, so a {@code .git} the user keeps inside the project folder is never our repository.
 *
 * <p>Data safety: only an empty repository (no commit, no ref of any kind, no reflog, empty or absent index) is
 * completed, in place. Every other state is byte-for-byte unchanged afterwards.
 */
class RepoStateRepairTest {

    private static final long ID = 41L;

    // ---------- states that are completed or created ----------

    @Test
    void absentRepositoryIsCreatedWithTheInitialVersion(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        assertEquals(RepoState.Kind.ABSENT, rig.repo.repoState(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertInitialVersion(rig);
    }

    /** Exactly what the race left: create() failed on config.lock after writing HEAD and the directories. */
    @Test
    void halfMadeRepositoryFromTheRaceIsCompletedInPlace(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.createDirectories(git);
        Files.writeString(git.resolve("config.lock"), "held by the reader");
        try (Repository r = raw(rig)) {
            assertThrows(IOException.class, () -> r.create(true));
        }
        Files.delete(git.resolve("config.lock"));
        // In-place proof: a file we leave in the layout must survive.
        Files.writeString(git.resolve("description"), "kept");
        assertFalse(rig.repo.isInitialized(ID), "objects/ alone is not initialised");
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertInitialVersion(rig);
        assertEquals("kept", Files.readString(git.resolve("description")), "completed in place, not recreated");
        assertEquals("uid-41", RepoIdentityGuard.readStamp(git));
    }

    /** The other order of the race: the reader's stamp won, so the config holds only the [awd] section. */
    @Test
    void halfMadeRepositoryWithOnlyTheStampInItsConfigIsCompleted(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.createDirectories(git.resolve("objects"));
        Files.createDirectories(git.resolve("refs/heads"));
        Files.writeString(git.resolve("HEAD"), "ref: refs/heads/master\n");
        Files.writeString(git.resolve("config"), "[awd]\n\tprojectUid = uid-41\n");
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertInitialVersion(rig);
        String config = Files.readString(git.resolve("config"));
        assertTrue(config.contains("repositoryformatversion"), config);
        assertTrue(config.contains("uid-41"), config);
    }

    /** A failed first init must not be the end: the next attempt (next change signal / next open) finishes it. */
    @Test
    void aFailedFirstInitIsRetriedAndCompleted(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        Path repos = Files.createDirectories(rig.repo.gitDir(ID).getParent());
        Files.setPosixFilePermissions(repos, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");   // init throws; logged and swallowed
            assertFalse(rig.repo.isInitialized(ID));
        } finally {
            Files.setPosixFilePermissions(repos, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");   // the retry
        assertInitialVersion(rig);
    }

    /** "Repair on next open": the status read of an opened project asks for the completion. */
    @Test
    void openingTheProjectRequestsTheRepair(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = VersionTestRig.managedForwardingAutoEnable(tmp, ID, "uid-41");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.txt"), "初稿");
        try (Repository r = raw(rig)) { r.create(true); }
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID));

        rig.lifecycle.requestRepair(ID, 9100L);

        assertInitialVersion(rig);
    }

    /** A reader opening the half-made repository (e.g. the version panel) does not stamp it any more. */
    @Test
    void openingAnUnbornRepositoryDoesNotStampIt(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        assertNull(rig.repo.resolveRef(ID, "HEAD"));   // goes through open() and the identity guard

        assertNull(RepoIdentityGuard.readStamp(rig.repo.gitDir(ID)));
        Map<String, String> after = snapshot(rig.repo.gitDir(ID));
        after.remove("info/");
        after.remove("info/exclude");
        assertEquals(before, after, "a read writes nothing but our exclude rules");
    }

    // ---------- states that are left alone ----------

    @Test
    void healthyRepositoryIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        rig.sessions.enableVersionRecording(ID, "陆知微", "x@example.test");

        assertEquals(RepoState.Kind.READY, rig.repo.repoState(ID));
        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
    }

    /** A repository an older app version made: unstamped, with its own history that matches the folder. */
    @Test
    void repositoryFromAnOlderVersionKeepsItsHistoryAndIsStampedOnOpen(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        String oldHead;
        try (Repository r = raw(rig); Git git = new Git(r)) {
            r.create(true);
            git.add().addFilepattern(".").call();
            oldHead = git.commit().setMessage("初始版本\n\nX-AWD-Kind: session\n").setAuthor("旧版", "old@example.test").call().getName();
        }
        assertNull(RepoIdentityGuard.readStamp(rig.repo.gitDir(ID)));
        assertEquals(RepoState.Kind.READY, rig.repo.repoState(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertEquals(oldHead, rig.repo.resolveRef(ID, rig.repo.mainBranch()), "no new initial version on top");
        assertEquals(1, rig.repo.log(ID, rig.repo.mainBranch(), 10).size());
        assertEquals("uid-41", RepoIdentityGuard.readStamp(rig.repo.gitDir(ID)), "legacy repo stamped on first open");
    }

    /** The user keeps a git repository of their own in the project folder: a different path from ours. */
    @Test
    void usersOwnGitRepositoryInTheProjectFolderIsNeverTouched(@TempDir Path tmp) throws Exception {
        Path folder = Files.createDirectories(tmp.resolve("案卷"));
        Files.writeString(folder.resolve("合同.txt"), "初稿");
        Path nested = Files.createDirectories(folder.resolve("附件"));
        Files.writeString(nested.resolve("证据.txt"), "证据");
        String userHead;
        try (Git user = Git.init().setDirectory(folder.toFile()).setInitialBranch("main").call()) {
            user.add().addFilepattern(".").call();
            userHead = user.commit().setMessage("mine").setAuthor("律师", "lawyer@example.test").call().getName();
            Files.writeString(folder.resolve("合同.txt"), "二稿");
            user.stashCreate().call();
        }
        try (Git sub = Git.init().setDirectory(nested.toFile()).call()) {
            sub.add().addFilepattern(".").call();
            sub.commit().setMessage("sub").setAuthor("律师", "lawyer@example.test").call();
        }
        Map<String, String> userGitBefore = snapshot(folder.resolve(".git"));
        Map<String, String> subGitBefore = snapshot(nested.resolve(".git"));

        VersionTestRig rig = VersionTestRig.localFolder(tmp.resolve("data"), ID, "uid-41", folder);
        assertFalse(rig.repo.gitDir(ID).startsWith(folder), "our repository lives outside the user's folder");
        assertEquals(RepoState.Kind.ABSENT, rig.repo.repoState(ID), "their .git is not our repository");

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertInitialVersion(rig);
        assertEquals(userGitBefore, snapshot(folder.resolve(".git")), "the user's repository is byte-identical");
        assertEquals(subGitBefore, snapshot(nested.resolve(".git")));
        List<String> ours = rig.repo.listPaths(ID, rig.repo.mainBranch());
        assertFalse(ours.stream().anyMatch(p -> p.startsWith(".git/") || p.contains("/.git/")), ours.toString());
        try (Git user = Git.open(folder.toFile())) {
            assertEquals(userHead, user.getRepository().resolve("refs/heads/main").name());
        }
    }

    @Test
    void refsWithoutCommitsAreLeftExactlyAsTheyAre(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Path git = rig.repo.gitDir(ID);
        Files.createDirectories(git.resolve("refs/tags"));
        Files.writeString(git.resolve("refs/tags/v1"), "0123456789abcdef0123456789abcdef01234567\n");
        assertLeftAlone(rig, "ref");
    }

    @Test
    void commitsOnAnotherBranchWithoutTheMainBranchAreLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        try (Repository r = raw(rig)) {
            ObjectId commit = commitObject(r);
            var update = r.updateRef("refs/heads/draft/1");
            update.setNewObjectId(commit);
            update.forceUpdate();
        }
        assertLeftAlone(rig, "ref");
    }

    @Test
    void aDanglingCommitWithoutAnyRefIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        try (Repository r = raw(rig)) { commitObject(r); }
        assertLeftAlone(rig, "commit");
    }

    @Test
    void aStashIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Path git = rig.repo.gitDir(ID);
        String commit;
        try (Repository r = raw(rig)) { commit = commitObject(r).name(); }
        Files.writeString(git.resolve("refs/stash"), commit + "\n");
        Files.createDirectories(git.resolve("logs/refs"));
        Files.writeString(git.resolve("logs/refs/stash"), "0000000000000000000000000000000000000000 " + commit + " x <x> 0 +0000\tWIP\n");
        assertLeftAlone(rig, "ref");
    }

    @Test
    void aPackedRefIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve("packed-refs"),
                "# pack-refs with: peeled fully-peeled sorted\n0123456789abcdef0123456789abcdef01234567 refs/remotes/origin/main\n");
        assertLeftAlone(rig, "packed ref");
    }

    @Test
    void stagedFilesWithoutACommitAreLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        try (Repository r = raw(rig); ObjectInserter ins = r.newObjectInserter()) {
            ObjectId blob = ins.insert(Constants.OBJ_BLOB, "staged".getBytes(StandardCharsets.UTF_8));
            ins.flush();
            DirCache index = r.lockDirCache();
            DirCacheBuilder builder = index.builder();
            DirCacheEntry entry = new DirCacheEntry("合同.txt");
            entry.setFileMode(FileMode.REGULAR_FILE);
            entry.setObjectId(blob);
            builder.add(entry);
            builder.commit();
        }
        assertLeftAlone(rig, "staged");
    }

    @Test
    void corruptedConfigWithoutTheMainBranchIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve("config"), "[core\n\tbare = = true\n");
        assertLeftAlone(rig, "corrupted config");
    }

    @Test
    void corruptedConfigWithTheMainBranchIsNotRewritten(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        Files.writeString(rig.repo.gitDir(ID).resolve("config"), "[core\n\tbare = = true\n");
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        assertEquals(RepoState.Kind.READY, rig.repo.repoState(ID));
        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
    }

    @Test
    void detachedHeadWithoutRefsIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve("HEAD"), "0123456789abcdef0123456789abcdef01234567\n");
        assertLeftAlone(rig, "HEAD is detached");
    }

    @Test
    void aLockFileMeansLeaveItForNow(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Files.writeString(rig.repo.gitDir(ID).resolve("index.lock"), "");
        assertLeftAlone(rig, "lock file");
    }

    /** Team server: prepare-remote's empty repository must never get a commit of its own before the first push. */
    @Test
    void repositoryWaitingForTheFirstPushIsLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        rig.repo.initEmptyForReceive(ID);
        assertEquals(RepoState.Kind.AWAITING_FIRST_PUSH, rig.repo.repoState(ID));
        assertTrue(rig.repo.repositoryExists(ID));
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        rig.sessions.enableVersionRecording(ID, "陆知微", "x@example.test");
        rig.lifecycle.requestRepair(ID, 9100L);

        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
        assertFalse(Files.exists(rig.repo.workTree(ID).resolve(".awd")));
    }

    /** Prepared by an older server version: no marker, but the non-bare layout (init always writes bare = true). */
    @Test
    void olderReceiveTargetWithoutTheMarkerIsStillLeftAlone(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = managedWithFile(tmp);
        try (Repository r = raw(rig)) {
            r.create();
            r.updateRef(Constants.HEAD).link("refs/heads/master");
        }
        assertEquals(RepoState.Kind.AWAITING_FIRST_PUSH, rig.repo.repoState(ID));
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertEquals(before, snapshot(rig.repo.gitDir(ID)));
    }

    /** Another project's empty repository (two databases on one storage root) is refused, not taken over. */
    @Test
    void anotherProjectsEmptyRepositoryIsNotTakenOver(@TempDir Path tmp) throws Exception {
        VersionTestRig rig = halfMade(tmp);
        Path config = rig.repo.gitDir(ID).resolve("config");
        Files.writeString(config, Files.readString(config) + "[awd]\n\tprojectUid = uid-someone-else\n");
        Map<String, String> before = snapshot(rig.repo.gitDir(ID));

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");

        assertFalse(rig.repo.isInitialized(ID));
        Map<String, String> after = snapshot(rig.repo.gitDir(ID));
        after.remove("info/");
        after.remove("info/exclude");
        assertEquals(before, after);
    }

    // ---------- helpers ----------

    private static VersionTestRig managedWithFile(Path tmp) throws IOException {
        VersionTestRig rig = VersionTestRig.managed(tmp, ID, "uid-41");
        Files.createDirectories(rig.repo.workTree(ID));
        Files.writeString(rig.repo.workTree(ID).resolve("合同.txt"), "初稿");
        return rig;
    }

    /** An empty layout as JGit's create(true) leaves it, no commit. */
    private static VersionTestRig halfMade(Path tmp) throws IOException {
        VersionTestRig rig = managedWithFile(tmp);
        try (Repository r = raw(rig)) { r.create(true); }
        assertEquals(RepoState.Kind.INCOMPLETE_EMPTY, rig.repo.repoState(ID), "fixture starts empty");
        return rig;
    }

    private static Repository raw(VersionTestRig rig) throws IOException {
        return new FileRepositoryBuilder().setGitDir(rig.repo.gitDir(ID).toFile())
                .setWorkTree(rig.repo.workTree(ID).toFile()).build();
    }

    private static ObjectId commitObject(Repository r) throws IOException {
        try (ObjectInserter ins = r.newObjectInserter()) {
            ObjectId tree = ins.insert(new TreeFormatter());
            CommitBuilder c = new CommitBuilder();
            c.setTreeId(tree);
            PersonIdent who = new PersonIdent("律师", "lawyer@example.test");
            c.setAuthor(who);
            c.setCommitter(who);
            c.setMessage("their own work");
            ObjectId id = ins.insert(c);
            ins.flush();
            return id;
        }
    }

    private static void assertLeftAlone(VersionTestRig rig, String reasonFragment) throws Exception {
        Path git = rig.repo.gitDir(ID);
        RepoState state = RepoState.inspect(git, rig.repo.mainBranch());
        assertEquals(RepoState.Kind.INCOMPLETE_UNSAFE, state.kind());
        assertTrue(state.reason().contains(reasonFragment), state.reason());
        Map<String, String> before = snapshot(git);

        rig.lifecycle.autoEnableNow(ID, 9100L, "陆知微");
        VersionException refused = assertThrows(VersionException.class,
                () -> rig.sessions.enableVersionRecording(ID, "陆知微", "x@example.test"));
        assertTrue(refused.isUserFacing());
        assertThrows(VersionException.class, () -> rig.repo.init(ID, "陆知微", "x@example.test"));
        assertThrows(VersionException.class, () -> rig.repo.initEmptyForReceive(ID));
        assertThrows(VersionException.class, () -> rig.sessions.prepareRemoteRepository(ID, 9100L, "陆知微"));
        assertEquals("UNSAFE", rig.lifecycle.requestRepair(ID, 9100L), "the versions view says why");

        assertEquals(before, snapshot(git), "nothing written, nothing deleted");
        assertFalse(rig.repo.isInitialized(ID));
        assertFalse(Files.exists(rig.repo.workTree(ID).resolve(".awd")), "nothing written into the user's folder");
        assertEquals("初稿", Files.readString(rig.repo.workTree(ID).resolve("合同.txt")));
    }

    private static void assertInitialVersion(VersionTestRig rig) throws IOException {
        assertTrue(rig.repo.isInitialized(ID), "main branch exists");
        assertEquals(RepoState.Kind.READY, rig.repo.repoState(ID));
        String head = rig.repo.resolveRef(ID, rig.repo.mainBranch());
        assertNotNull(head);
        assertEquals(1, rig.repo.log(ID, rig.repo.mainBranch(), 10).size());
        assertEquals("初稿", new String(rig.repo.readBlobAtCommit(ID, head, "合同.txt"), StandardCharsets.UTF_8));
    }

    /** Relative path → SHA-256 of every file (and a marker for every directory) under {@code dir}. */
    static Map<String, String> snapshot(Path dir) throws Exception {
        Map<String, String> out = new TreeMap<>();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return out;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.put(rel + "/", "dir");
                } else {
                    out.put(rel, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));
                }
            }
        }
        return out;
    }
}
