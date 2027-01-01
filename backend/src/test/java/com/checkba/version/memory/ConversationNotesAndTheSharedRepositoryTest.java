// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.model.entity.MemoryEntry;
import com.checkba.version.BareHub;
import com.checkba.version.memory.MemoryFileCodec.MemoryFileData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Earlier versions put notes of one conversation, and their lines in the project index, into the shared repository of project
 * memory. A new version neither writes nor imports them. What is already there stays, and text and times of what people wrote
 * are treated as before (dev-board#2668).
 */
class ConversationNotesAndTheSharedRepositoryTest {

    private static final String SECRET = "客户的底价是八千万";

    @TempDir
    Path tmp;

    private String hubUrl;
    private OldVersion old;

    @BeforeEach
    void setUp() throws Exception {
        hubUrl = BareHub.init(tmp.resolve("hub.git"));
        old = new OldVersion();
    }

    private MemorySyncTestMachine machine(String name, long project) {
        return new MemorySyncTestMachine(tmp.resolve(name), hubUrl, MemoryRealm.project(project));
    }

    /** The same shared repository after the case library is upgraded: every push passes the check of the library. */
    private String upgradedLibrary() {
        return GuardedHub.url(tmp.resolve("hub.git"), MemoryRealm.project(1));
    }

    private static String index(String... lines) {
        return "# 项目\n\n手写的说明\n\n<!-- memory-topics:start -->\n" + String.join("", lines) + "<!-- memory-topics:end -->\n";
    }

    private static String line(String title, String uid, String hook) {
        return "- [" + title + "](legacy/" + uid + ".md) — " + hook + "\n";
    }

    /** What the version before this change does in one sync: the same steps on the same repository service. */
    private class OldVersion {
        final MemorySyncTestMachine m = machine("old", 1);
        final String key = m.realm.repoKey();
        final String shared = UUID.randomUUID().toString(), secret = UUID.randomUUID().toString(), indexUid = UUID.randomUUID().toString();
        String indexText = index(line("底价", secret, SECRET), line("合同", shared, "普通的一条"));
        long indexTime = 1_000_000L;
        String url = hubUrl, secretText = SECRET, sharedText = "普通的一条";

        byte[] file(String uid, String scope, String title, String text, long time) {
            return MemoryFileCodec.encode(new MemoryFileData(uid, scope, "fact", title, text, 0.5, false,
                    "conversation".equals(scope) ? "alice-1" : null, null, null,
                    uid.equals(indexUid) ? Map.of("documentPath", "remember.md") : null, 1000L, time, false));
        }

        void sync() throws Exception {
            assertTrue(trySync().pushed());
        }

        MemoryRepoService.PushOutcome trySync() throws Exception {
            commit();
            return m.repo.pushToRemote(key, url, null, null);
        }

        /**
         * A change of this computer made before it saw {@code remote}, merged with it the way the old version merges
         * ({@code keepNote}: a file the library deleted stays) and pushed.
         */
        MemoryRepoService.PushOutcome mergeAndPush(String text, String remote, boolean keepNote) throws Exception {
            String base = remote + "^";
            m.repo.fetchFromRemote(key, url, null, null);
            m.repo.hardResetTo(key, m.repo.resolveRef(key, base));
            Path work = m.repo.workTree(key);
            if (!keepNote) Files.delete(work.resolve("conversation/" + secret + ".md"));
            sharedText = text;
            write(work, "project/" + shared + ".md", file(shared, "project", "合同", text, 4000L));
            m.repo.commitAll(key, "old", "old", "old@test");
            m.repo.commitMergeWithSecondParent(key, remote, "merge", "old", "old@test");
            return m.repo.pushToRemote(key, url, null, null);
        }

        /** One sync whose push never happened, for example because the computer was offline. */
        void commit() throws Exception {
            m.repo.init(key);
            String remote = m.repo.fetchFromRemote(key, url, null, null);
            if (remote != null) m.repo.hardResetTo(key, remote);
            Path work = m.repo.workTree(key);
            // import: last write wins, an equal time takes the file
            Path indexFile = work.resolve("project/" + indexUid + ".md");
            if (Files.exists(indexFile)) {
                MemoryFileData data = MemoryFileCodec.decode(indexUid, Files.readAllBytes(indexFile));
                if (!data.memoryValue().equals(indexText) && data.updatedAtMs() >= indexTime) {
                    indexText = data.memoryValue();
                    indexTime = data.updatedAtMs();
                }
            }
            // export: every row, and a file that is missing is written again
            write(work, "project/" + shared + ".md", file(shared, "project", "合同", sharedText, 2000L));
            write(work, "conversation/" + secret + ".md", file(secret, "conversation", "底价", secretText, 2000L));
            write(work, "project/" + indexUid + ".md", file(indexUid, "project", "项目", indexText, indexTime));
            m.repo.commitAll(key, "old", "old", "old@test");
        }

        private void write(Path work, String path, byte[] bytes) throws Exception {
            Path target = work.resolve(path);
            String uid = target.getFileName().toString().replace(".md", "");
            if (Files.exists(target) && MemoryFileCodec.decode(uid, Files.readAllBytes(target)).semanticallyEquals(MemoryFileCodec.decode(uid, bytes))) return;
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
        }
    }

    private String hubHead(MemorySyncTestMachine m) {
        return m.repo.fetchFromRemote(m.realm.repoKey(), hubUrl, null, null);
    }

    /** The current tree of the shared repository, all files as one text. */
    private String hubTree(MemorySyncTestMachine m) {
        String head = hubHead(m);
        StringBuilder all = new StringBuilder();
        for (String path : m.repo.listPaths(m.realm.repoKey(), head)) {
            all.append(path).append('\n').append(new String(m.repo.readBlobAtCommit(m.realm.repoKey(), head, path), StandardCharsets.UTF_8)).append('\n');
        }
        return all.toString();
    }

    private static String database(MemorySyncTestMachine m) {
        StringBuilder all = new StringBuilder();
        m.db.values().forEach(e -> all.append(e.getMemoryKey()).append(' ').append(e.getMemoryValue()).append('\n'));
        return all.toString();
    }

    private static void nothingPrivate(MemorySyncTestMachine m) {
        assertFalse(database(m).contains("底价"), database(m));
    }

    @Test
    void aNewMemberOfAnOldRepositoryGetsNothingPrivate() throws Exception {
        old.sync();
        String before = hubHead(old.m);
        assertTrue(hubTree(old.m).contains(SECRET), "the old state is set up");
        MemorySyncTestMachine bob = machine("bob", 2);
        bob.syncNow();
        nothingPrivate(bob);
        assertTrue(database(bob).contains("普通的一条"));
        assertTrue(bob.byUid(old.indexUid).getMemoryValue().contains("手写的说明"), "text of a person stays");
        assertEquals(before, hubHead(bob), "files of an earlier version stay as they are");
    }

    @Test
    void anOldVersionAndANewOneDoNotAnswerEachOther() throws Exception {
        old.sync();
        MemorySyncTestMachine bob = machine("bob", 2);
        bob.syncNow();
        String quiet = hubHead(bob);
        for (int i = 0; i < 4; i++) {
            old.sync();
            bob.syncNow();
            assertEquals(quiet, hubHead(bob), "round " + i);
        }
    }

    @Test
    void anUpgradedDatabaseSendsNothingPrivateToANewRepository() {
        MemorySyncTestMachine alice = machine("alice", 4);
        MemoryEntry shared = alice.addEntry("project", "合同", "普通的一条"), note = alice.addEntry("conversation", "底价", SECRET);
        shared.setUid(UUID.randomUUID().toString());
        note.setUid(UUID.randomUUID().toString());
        MemoryEntry index = alice.addEntry("project", "项目", index(line("底价", note.getUid(), SECRET), line("合同", shared.getUid(), "普通的一条")));
        index.setUid(UUID.randomUUID().toString());
        LocalDateTime time = index.getUpdatedAt();
        alice.syncNow();
        String tree = hubTree(alice), quiet = hubHead(alice);
        assertFalse(tree.contains(SECRET) || tree.contains(note.getUid()), tree);
        assertTrue(tree.contains("[合同]") && tree.contains("手写的说明"), tree);
        assertEquals(SECRET, alice.byKey("底价").getMemoryValue(), "her note stays");
        MemorySyncTestMachine bob = machine("bob", 2);
        bob.syncNow();
        nothingPrivate(bob);
        alice.syncNow();
        assertEquals(quiet, hubHead(alice), "nothing left to do");
        assertEquals(time, index.getUpdatedAt(), "old text gets no new time");
    }

    /** Alice still has the line of an earlier version in her row; a colleague has written into the index since. */
    @Test
    void theNewestTextOfAPersonWins() {
        MemorySyncTestMachine alice = machine("alice", 4), bob = machine("bob", 2);
        MemoryEntry shared = alice.addEntry("project", "合同", "普通的一条"), note = alice.addEntry("conversation", "底价", SECRET);
        shared.setUid(UUID.randomUUID().toString());
        note.setUid(UUID.randomUUID().toString());
        MemoryEntry index = alice.addEntry("project", "项目", index(line("底价", note.getUid(), SECRET), line("合同", shared.getUid(), "普通的一条")));
        index.setUid(UUID.randomUUID().toString());
        LocalDateTime start = LocalDateTime.now().minusHours(3);
        index.setUpdatedAt(start);
        alice.syncNow();
        bob.syncNow();
        assertEquals(start.withNano(0), bob.byUid(index.getUid()).getUpdatedAt().withNano(0));

        write(bob, index.getUid(), "手写的说明", "Bob 的新说明", start.plusHours(1));
        bob.syncNow();
        alice.syncNow();
        assertTrue(index.getMemoryValue().contains("Bob 的新说明"), index.getMemoryValue());
        assertFalse(index.getMemoryValue().contains(SECRET), "the row of the newer text is clean");
        assertTrue(hubTree(alice).contains("Bob 的新说明"));

        // both wrote while the other was away: the later one wins, whoever syncs first
        write(alice, index.getUid(), "Bob 的新说明", "Alice 更早写的", start.plusHours(2));
        write(bob, index.getUid(), "Bob 的新说明", "Bob 更晚写的", start.plusHours(2).plusMinutes(10));
        bob.syncNow();
        alice.syncNow();
        bob.syncNow();
        for (MemorySyncTestMachine m : List.of(alice, bob)) {
            assertTrue(m.byUid(index.getUid()).getMemoryValue().contains("Bob 更晚写的"), m.byUid(index.getUid()).getMemoryValue());
        }
        assertFalse(hubTree(alice).contains("Alice 更早写的"));
    }

    /** An old version keeps syncing after the case library is upgraded; the library takes none of its private notes. */
    @Test
    void anUpgradedLibraryTurnsAwayAPrivateNoteOfAnOldVersion() throws Exception {
        old.sync();
        old.url = upgradedLibrary();
        String before = hubHead(old.m);

        old.secretText = "新的底价是九千万";
        MemoryRepoService.PushOutcome note = old.trySync();
        assertFalse(note.pushed(), "a changed note of one conversation: " + note.message());
        assertEquals(before, hubHead(old.m));
        assertFalse(hubTree(old.m).contains("九千万"));

        // a line of the index that points at that note is turned away too, even with the note itself unchanged
        old.secretText = SECRET;
        old.indexText = index(line("底价", old.secret, "九千万"), line("合同", old.shared, "普通的一条"));
        old.indexTime = 3_000_000L;
        MemoryRepoService.PushOutcome link = old.trySync();
        assertFalse(link.pushed(), "a new link to a note of one conversation: " + link.message());
        assertEquals(before, hubHead(old.m));
        assertFalse(hubTree(old.m).contains("九千万"));

        // what is not private still goes through
        old.indexText = index(line("底价", old.secret, SECRET), line("合同", old.shared, "普通的一条"));
        old.indexTime = 1_000_000L;
        old.sharedText = "改过的一条";
        assertTrue(old.trySync().pushed());
        assertTrue(hubTree(old.m).contains("改过的一条"));
        assertFalse(hubTree(old.m).contains("九千万"));
    }

    /**
     * A computer that was away for a very long time has more commits than the library takes at once. It goes back to
     * the version of the library and writes what its database holds as one commit, so it does not stay stuck.
     */
    @Test
    void aComputerWithMoreCommitsThanTheLibraryTakesStillSyncs() throws Exception {
        MemorySyncTestMachine alice = new MemorySyncTestMachine(tmp.resolve("alice"), upgradedLibrary(), MemoryRealm.project(4));
        MemoryEntry shared = alice.addEntry("project", "合同", "普通的一条");
        alice.syncNow();
        String before = hubHead(alice);
        try (org.eclipse.jgit.api.Git git = org.eclipse.jgit.api.Git.open(alice.repo.workTree(alice.realm.repoKey()).toFile());
             org.eclipse.jgit.lib.ObjectInserter ins = ((org.eclipse.jgit.internal.storage.file.ObjectDirectory)
                     git.getRepository().getObjectDatabase()).newPackInserter()) {
            org.eclipse.jgit.lib.Repository repo = git.getRepository();
            org.eclipse.jgit.lib.ObjectId tip = repo.resolve("master"), tree = repo.resolve("master^{tree}");
            org.eclipse.jgit.lib.PersonIdent who = new org.eclipse.jgit.lib.PersonIdent("alice", "alice@test");
            for (int i = 0; i <= MemoryReceiveGuard.Limits.DEFAULT.commits(); i++) {
                org.eclipse.jgit.lib.CommitBuilder c = new org.eclipse.jgit.lib.CommitBuilder();
                c.setTreeId(tree);
                c.setParentId(tip);
                c.setAuthor(who);
                c.setCommitter(who);
                c.setMessage("记忆更新 " + i);
                tip = ins.insert(c);
            }
            ins.flush();
            org.eclipse.jgit.lib.RefUpdate master = repo.updateRef("refs/heads/master");
            master.setNewObjectId(tip);
            master.update();
        }
        shared.setMemoryValue("离线时改过的一条");
        shared.setUpdatedAt(LocalDateTime.now().plusMinutes(1));
        alice.syncNow();
        assertTrue(hubTree(alice).contains("离线时改过的一条"), hubTree(alice));
        assertEquals(before, alice.repo.resolveRef(alice.realm.repoKey(), hubHead(alice) + "^"), "as one commit");
    }

    /** The library says why it turned a push away, and the reason reaches the computer that pushed. */
    @Test
    void aTurnedAwayPushSaysWhy() throws Exception {
        old.sync();
        old.url = upgradedLibrary();
        old.secretText = "新的底价是九千万";
        MemoryRepoService.PushOutcome note = old.trySync();
        assertFalse(note.pushed());
        assertTrue(note.message().contains(MemoryReceiveGuard.rejectedReason()), note.message());
    }

    /**
     * What a library says when it turns a push away reaches the log, so it is kept to one short line: a library can
     * not write lines of its own into the log. What it says stays readable.
     */
    @Test
    void whatALibrarySaysIsKeptToOneShortLine() throws Exception {
        old.sync();
        String says = "first line\nWARN made-up entry\r\n\u001b[31mred\u2028" + "y".repeat(5000);
        old.url = GuardedHub.url(tmp.resolve("hub.git"), MemoryRealm.project(1), (pack, commands) -> {
            for (org.eclipse.jgit.transport.ReceiveCommand cmd : commands) {
                cmd.setResult(org.eclipse.jgit.transport.ReceiveCommand.Result.REJECTED_OTHER_REASON, says);
            }
        });
        old.sharedText = "改过的一条";
        MemoryRepoService.PushOutcome out = old.trySync();
        assertFalse(out.pushed());
        String m = out.message();
        assertTrue(m.contains("first line WARN made-up entry"), m);
        assertTrue(m.chars().noneMatch(c -> Character.isISOControl(c) || c == '\u2028' || c == '\u2029'), m);
        String said = m.substring(m.indexOf(" (") + 2, m.lastIndexOf(')'));
        assertEquals(MemoryRepoService.REMOTE_MESSAGE_CHARS, said.length(), said);
        assertTrue(said.endsWith("…"), said);
    }

    /**
     * A project note larger than the size the library reads whole is still shared. Before, the library turned it
     * away, the computer dropped its unsent history, exported the same note again from its database, and was turned
     * away again on every sync.
     */
    @Test
    void aLargeProjectNoteIsSentAndNothingIsLeftWaiting() {
        MemorySyncTestMachine m = machine("large", 1);
        m.cfg.setUrl(upgradedLibrary());
        String text = "大".repeat((int) (MemoryReceiveGuard.MAX_BLOB_BYTES / 2)) + "末尾";
        m.addEntry("project", "长篇", text).setUid(UUID.randomUUID().toString());
        m.syncNow();
        assertFalse(Boolean.TRUE.equals(m.cfg.getPendingUpload()), "nothing is left waiting to be sent");
        assertTrue(hubTree(m).contains("末尾"), "the large note is in the library");
        m.addEntry("project", "短的", "后来的一条").setUid(UUID.randomUUID().toString());
        m.syncNow();
        assertFalse(Boolean.TRUE.equals(m.cfg.getPendingUpload()));
        assertTrue(hubTree(m).contains("后来的一条"));
    }

    /** A computer that synced with an old version while offline is upgraded: its private notes stay home and it is not stuck. */
    @Test
    void anUpgradedComputerWithPrivateNotesItNeverSentIsNotStuck() throws Exception {
        old.commit();
        upgradeAndSync(old);
        assertTrue(hubTree(old.m).contains("普通的一条"));
    }

    @Test
    void anUpgradedComputerIsNotStuckWhenColleaguesHaveSyncedMeanwhile() throws Exception {
        old.commit();
        MemorySyncTestMachine bob = machine("bob", 2);
        bob.addEntry("project", "Bob 的", "Bob 写的一条").setUid(UUID.randomUUID().toString());
        bob.syncNow();
        upgradeAndSync(old);
        String tree = hubTree(old.m);
        assertTrue(tree.contains("普通的一条") && tree.contains("Bob 写的一条"), tree);
    }

    /**
     * The owner takes the note out of the library. An old version that merges its own change with that brings the note
     * back; the library turns it away and says to upgrade. Without such a note the same old version syncs as before.
     */
    @Test
    void anOldVersionCannotBringBackARemovedNoteAndOtherwiseStillSyncs() throws Exception {
        old.sync();
        MemorySyncTestMachine owner = machine("owner", 3);
        String secretPath = "conversation/" + old.secret + ".md", ownerKey = owner.realm.repoKey();
        owner.repo.init(ownerKey);
        owner.repo.hardResetTo(ownerKey, owner.repo.fetchFromRemote(ownerKey, hubUrl, null, null));
        Files.delete(owner.repo.workTree(ownerKey).resolve(secretPath));
        owner.repo.commitAll(ownerKey, "remove", "owner", "owner@test");
        assertTrue(owner.repo.pushToRemote(ownerKey, hubUrl, null, null).pushed());
        String removed = hubHead(owner);

        old.url = upgradedLibrary();
        MemoryRepoService.PushOutcome back = old.mergeAndPush("改过的一条", removed, true);
        assertFalse(back.pushed(), "the removed note came back: " + back.message());
        assertTrue(back.message().contains("升级"), back.message());
        assertEquals(removed, hubHead(owner));

        MemoryRepoService.PushOutcome without = old.mergeAndPush("又改过的一条", removed, false);
        assertTrue(without.pushed(), without.message());
        String tree = hubTree(owner);
        assertTrue(tree.contains("又改过的一条"), tree);
        assertFalse(tree.contains(secretPath), tree);
    }

    /** An upgraded computer whose push meets the removal of an old note does not bring the note back in its second try. */
    @Test
    void anUpgradedComputerThatMeetsTheRemovalWhilePushingStillSyncs() throws Exception {
        old.sync();
        MemorySyncTestMachine owner = machine("owner", 3);
        String secretPath = "conversation/" + old.secret + ".md", ownerKey = owner.realm.repoKey();
        owner.repo.init(ownerKey);
        owner.repo.hardResetTo(ownerKey, owner.repo.fetchFromRemote(ownerKey, hubUrl, null, null));
        Files.delete(owner.repo.workTree(ownerKey).resolve(secretPath));
        owner.repo.commitAll(ownerKey, "remove", "owner", "owner@test");

        MemorySyncTestMachine bob = machine("bob", 2);
        bob.syncNow();
        bob.addEntry("project", "Bob 的", "Bob 写的一条").setUid(UUID.randomUUID().toString());
        bob.cfg.setUrl(upgradedLibrary());
        bob.beforeNextPush = () -> assertTrue(owner.repo.pushToRemote(ownerKey, hubUrl, null, null).pushed());
        bob.syncNow();
        assertFalse(Boolean.TRUE.equals(bob.cfg.getPendingUpload()), "the second try was turned away");
        String tree = hubTree(owner);
        assertTrue(tree.contains("Bob 写的一条") && !tree.contains(secretPath), tree);
    }

    /** A shared repository that is not checked, or was written before the upgrade: the folder says project, the file does not. */
    @Test
    void aFileWhoseOwnScopeIsNotSharedHereIsNotImported() throws Exception {
        MemorySyncTestMachine alice = machine("alice", 4);
        String key = alice.realm.repoKey(), good = UUID.randomUUID().toString();
        alice.repo.init(key);
        Path work = alice.repo.workTree(key);
        List<String> scopes = java.util.Arrays.asList("conversation", "user", "global", "Conversation", "", null);
        for (String scope : scopes) {
            old.write(work, "project/" + UUID.randomUUID() + ".md", old.file("", scope, "底价", SECRET, 2000L));
        }
        old.write(work, "project/" + good + ".md", old.file(good, "project", "合同", "普通的一条", 2000L));
        alice.repo.commitAll(key, "old", "old", "old@test");
        assertTrue(alice.repo.pushToRemote(key, hubUrl, null, null).pushed());
        String before = hubHead(alice);

        MemorySyncTestMachine bob = machine("bob", 2);
        bob.syncNow();
        nothingPrivate(bob);
        assertEquals(1, bob.db.size(), database(bob));
        assertEquals("普通的一条", bob.byUid(good).getMemoryValue());
        assertEquals(before, hubHead(bob), "the files are left as they are, not written again on every sync");
        bob.syncNow();
        assertFalse(Boolean.TRUE.equals(bob.cfg.getPendingUpload()));
    }

    /** What the library looks for in a topic list, the import takes out. */
    @Test
    void theImportLooksAtTheWholeTopicList() throws Exception {
        String second = "\n<!-- memory-topics:start -->\n" + line("底价", old.secret, SECRET) + "<!-- memory-topics:end -->\n";
        String open = "\n<!-- memory-topics:start -->\n" + line("底价", old.secret, SECRET);
        String sharedLine = line("合同", old.shared, "普通的一条");
        for (String text : List.of(
                index(sharedLine) + second,
                index(sharedLine) + open,
                index(sharedLine, "- [好](legacy/" + old.shared + ".md) [底价](legacy/" + old.secret + ".md) — " + SECRET + "\n"),
                index(sharedLine, "- [底价](conversation/" + old.secret + ".md) — " + SECRET + "\n"),
                index(sharedLine, "- [底价](conversation/" + old.shared + ".md) — " + SECRET + "\n"),
                "x".repeat((int) MemoryReceiveGuard.MAX_BLOB_BYTES + 1) + "\n" + index(sharedLine, line("底价", old.secret, SECRET)))) {
            String clean = com.checkba.service.ai.memory.document.MemoryDocumentService.withLinksOnlyTo(text, old.shared::equals);
            assertFalse(clean.contains(SECRET), clean.substring(Math.max(0, clean.length() - 400)));
            assertTrue(clean.contains(sharedLine) && clean.contains("手写的说明"));
            assertEquals(clean, com.checkba.service.ai.memory.document.MemoryDocumentService.withLinksOnlyTo(clean, old.shared::equals));
        }
        String nothingToTakeOut = index(sharedLine) + "\n自己写的 [底价](conversation/x.md)\n";
        assertEquals(nothingToTakeOut, com.checkba.service.ai.memory.document.MemoryDocumentService.withLinksOnlyTo(nothingToTakeOut, old.shared::equals));
    }

    private void upgradeAndSync(OldVersion version) {
        MemorySyncTestMachine m = version.m;
        MemoryEntry shared = m.addEntry("project", "合同", "普通的一条"), note = m.addEntry("conversation", "底价", SECRET);
        shared.setUid(version.shared);
        note.setUid(version.secret);
        m.cfg.setUrl(upgradedLibrary());
        m.syncNow();
        assertFalse(Boolean.TRUE.equals(m.cfg.getPendingUpload()), "nothing is left waiting to be sent");
        String tree = hubTree(m);
        assertFalse(tree.contains(SECRET) || tree.contains(version.secret), tree);
        assertEquals(SECRET, m.byKey("底价").getMemoryValue(), "her note stays on her computer");
        m.syncNow();
        assertFalse(Boolean.TRUE.equals(m.cfg.getPendingUpload()));
    }

    private static void write(MemorySyncTestMachine m, String uid, String from, String to, LocalDateTime time) {
        MemoryEntry row = m.byUid(uid);
        assertTrue(row.getMemoryValue().contains(from), row.getMemoryValue());
        row.setMemoryValue(row.getMemoryValue().replace(from, to));
        row.setUpdatedAt(time);
    }
}
