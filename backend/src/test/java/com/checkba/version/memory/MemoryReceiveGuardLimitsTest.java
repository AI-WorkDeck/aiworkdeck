// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.version.memory.MemoryReceiveGuard.Kind;
import com.checkba.version.memory.MemoryReceiveGuard.Limits;
import com.checkba.version.memory.MemoryReceiveGuard.Rejection;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.internal.storage.file.ObjectDirectory;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.ReceivePack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** One push can make the check of a shared memory repository read only so much. */
class MemoryReceiveGuardLimitsTest {

    private static final Limits PLENTY = limits(1_000, 1_000, 1_000_000, 1_000_000);
    private static final MemoryRealm REALM = MemoryRealm.project(7);

    private static Limits limits(int commits, int files, long bytes, long entries) {
        return new Limits(commits, files, bytes, entries, 1_000_000);
    }

    @TempDir Path dir;
    private Git git;
    private Repository repo;
    private ObjectInserter ins;
    private ObjectId library;
    private final Map<String, ObjectId> files = new TreeMap<>();
    private final Map<String, ObjectId> notes = new TreeMap<>();

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call();
        repo = git.getRepository();
        ins = ((ObjectDirectory) repo.getObjectDatabase()).newPackInserter();
        file("first", "第一条");
        library = commit();
    }

    @AfterEach
    void tearDown() {
        ins.close();
        git.close();
    }

    private static byte[] note(String text) {
        return ("---\nscope: project\n---\n" + text + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private void file(String name, String text) throws Exception {
        files.put(name + ".md", ins.insert(Constants.OBJ_BLOB, note(text)));
    }

    private ObjectId commit(ObjectId... parents) throws Exception {
        TreeFormatter project = new TreeFormatter();
        for (var f : files.entrySet()) project.append(f.getKey(), FileMode.REGULAR_FILE, f.getValue());
        TreeFormatter root = new TreeFormatter();
        if (!notes.isEmpty()) {
            TreeFormatter conversation = new TreeFormatter();
            for (var f : notes.entrySet()) conversation.append(f.getKey(), FileMode.REGULAR_FILE, f.getValue());
            root.append("conversation", FileMode.TREE, ins.insert(conversation));
        }
        root.append("project", FileMode.TREE, ins.insert(project));
        CommitBuilder c = new CommitBuilder();
        c.setTreeId(ins.insert(root));
        c.setParentIds(parents);
        PersonIdent who = new PersonIdent("t", "t@example.invalid");
        c.setAuthor(who);
        c.setCommitter(who);
        c.setMessage("记忆更新");
        return ins.insert(c);
    }

    private Rejection check(Limits limits, ObjectId tip) throws Exception {
        ins.flush();
        return MemoryReceiveGuard.check(repo, tip, library, List.of(library), Set.of(), new MemoryReceiveGuard.Budget(limits));
    }

    /** Turned away for its amount with {@code few}, and taken when there is room. */
    private void tooMuch(String limit, Limits few, ObjectId tip) throws Exception {
        Rejection found = check(few, tip);
        assertNotNull(found, limit);
        assertEquals(Kind.TOO_MUCH, found.kind());
        assertTrue(found.what().startsWith(limit), found.what());
        assertNull(check(PLENTY, tip));
    }

    @Test
    void aPushWithTooManyCommitsIsTurnedAway() throws Exception {
        ObjectId tip = library;
        for (int i = 0; i < 5; i++) tip = commit(tip);
        assertNull(check(limits(5, 1_000, 1_000_000, 1_000_000), tip), "as many as allowed");
        tooMuch("commits", limits(4, 1_000, 1_000_000, 1_000_000), tip);
    }

    @Test
    void everyParentOfAMergeCounts() throws Exception {
        ObjectId[] parents = new ObjectId[6];
        for (int i = 0; i < parents.length; i++) {
            file("side" + i, "第 " + i + " 条");
            parents[i] = commit(library);
        }
        tooMuch("commits", limits(8, 1_000, 1_000_000, 1_000_000), commit(parents));
    }

    @Test
    void aPushWithTooManyFilesIsTurnedAway() throws Exception {
        for (int i = 0; i < 5; i++) file("n" + i, "第 " + i + " 条");
        ObjectId tip = commit(library);
        assertNull(check(limits(1_000, 5, 1_000_000, 1_000_000), tip), "as many as allowed");
        tooMuch("files", limits(1_000, 4, 1_000_000, 1_000_000), tip);
    }

    @Test
    void aPushWithTooManyBytesIsTurnedAway() throws Exception {
        file("long", "x".repeat(5_000));
        tooMuch("bytes", limits(1_000, 1_000, 5_000, 1_000_000), commit(library));
    }

    @Test
    void aPushWithTooMuchFrontMatterIsTurnedAway() throws Exception {
        for (int i = 0; i < 20; i++) file("n" + i, "第 " + i + " 条");
        tooMuch("frontMatter", new Limits(1_000, 1_000, 1_000_000, 1_000_000, 200), commit(library));
    }

    @Test
    void aPushWithTooManyTreeEntriesIsTurnedAway() throws Exception {
        for (int i = 0; i < 50; i++) file("n" + i, "第 " + i + " 条");
        ObjectId tip = library;
        for (int i = 0; i < 5; i++) {
            file("n0", "第 " + i + " 版");
            tip = commit(tip);
        }
        tooMuch("entries", limits(1_000, 1_000, 1_000_000, 200), tip);
    }

    /** A push that only adds conversation files, one content under many names, is measured like any other. */
    @Test
    void tooManyConversationFilesAreTurnedAwayForTheirNumber() throws Exception {
        ObjectId blob = ins.insert(Constants.OBJ_BLOB, note("同一段"));
        for (int i = 0; i < 20; i++) notes.put("n" + i + ".md", blob);
        ObjectId tip = commit(library);
        Rejection few = check(limits(1_000, 10, 1_000_000, 1_000_000), tip);
        assertEquals(Kind.TOO_MUCH, few.kind());
        assertTrue(few.what().startsWith("files"), few.what());
        assertEquals(Kind.CONVERSATION_FILE, check(PLENTY, tip).kind());
    }

    /** Pushes that are turned away again and again cannot make what is remembered of them grow without end. */
    @Test
    void onlySoManyNotesOfPushesThatWereTurnedAwayAreRemembered() throws Exception {
        Limits few = limits(1_000, 5, 1_000_000, 1_000_000);
        for (String push : List.of("a", "b")) {
            notes.clear();
            for (int i = 0; i < 3; i++) notes.put(push + i + ".md", ins.insert(Constants.OBJ_BLOB, note(push + i)));
            assertEquals(Kind.CONVERSATION_FILE, check(few, commit(library)).kind());
        }
        notes.clear();
        file("a0", "改过的文字");
        assertEquals(Kind.PRIVATE, check(few, commit(library)).kind(), "the first three are remembered");
        files.remove("a0.md");
        file("b0", "改过的文字");
        assertNull(check(few, commit(library)), "three more would be too many");
    }

    /** New texts of notes the library already holds are bounded too, even when it holds more notes than texts. */
    @Test
    void newTextsOfKnownNotesAreOnlyRememberedWithinTheLimit() throws Exception {
        ObjectId same = ins.insert(Constants.OBJ_BLOB, note("同一段"));
        for (int i = 0; i < 10; i++) notes.put("k" + i + ".md", same);
        library = commit(library);
        byte[] fresh = note("新的文字");
        notes.put("k0.md", ins.insert(Constants.OBJ_BLOB, fresh));
        Limits few = limits(1_000, 5, 1_000_000, 1_000_000);
        assertEquals(Kind.CONVERSATION_FILE, check(few, commit(library)).kind());
        notes.put("k0.md", same);
        files.put("other.md", ins.insert(Constants.OBJ_BLOB, fresh));
        assertNull(check(few, commit(library)), "the library alone holds more than the limit");
    }

    /** The same bytes under many names and in many versions are read, and counted, once. */
    @Test
    void theSameBytesAreReadOnce() throws Exception {
        byte[] same = note("同一段文字".repeat(100));
        ObjectId blob = ins.insert(Constants.OBJ_BLOB, same), tip = library;
        for (int v = 0; v < 10; v++) {
            for (int i = 0; i < 10; i++) files.put("v" + v + "n" + i + ".md", blob);
            tip = commit(tip);
        }
        ins.flush();
        AtomicInteger reads = new AtomicInteger();
        Repository watched = spy(repo);
        doAnswer(inv -> {
            ObjectReader reader = spy((ObjectReader) inv.callRealMethod());
            doAnswer(open -> {
                if (blob.equals(open.getArgument(0))) reads.incrementAndGet();
                return open.callRealMethod();
            }).when(reader).open(any(AnyObjectId.class), anyInt());
            return reader;
        }).when(watched).newObjectReader();
        assertNull(MemoryReceiveGuard.check(watched, tip, library, List.of(library), Set.of(),
                new MemoryReceiveGuard.Budget(limits(1_000, 1_000, same.length, 1_000_000))));
        assertEquals(1, reads.get());
    }

    /** All branches of one push share the limits, and the pushing computer is told why. */
    @Test
    void thePushIsToldThatItHoldsTooMuch() throws Exception {
        file("one", "x".repeat(3_000));
        ObjectId one = commit(library);
        file("one", "y".repeat(3_000));
        ObjectId two = commit(library);
        ins.flush();
        assertEquals(ReceiveCommand.Result.NOT_ATTEMPTED, hook(limits(10, 10, 10_000, 1_000), one, two).getResult());
        ReceiveCommand cmd = hook(limits(10, 10, 5_000, 1_000), one, two);
        assertEquals(ReceiveCommand.Result.REJECTED_OTHER_REASON, cmd.getResult());
        assertEquals(MemoryReceiveGuard.tooMuchReason(), cmd.getMessage());
        assertTrue(cmd.getMessage().contains("升级"), cmd.getMessage());
    }

    private ReceiveCommand hook(Limits limits, ObjectId one, ObjectId two) {
        ReceiveCommand a = new ReceiveCommand(ObjectId.zeroId(), one, "refs/heads/one");
        ReceiveCommand b = new ReceiveCommand(ObjectId.zeroId(), two, "refs/heads/two");
        try {
            var master = repo.updateRef("refs/heads/master");
            master.setNewObjectId(library);
            master.forceUpdate();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        MemoryReceiveGuard.preReceive(REALM, Set::of, limits).onPreReceive(new ReceivePack(repo), List.of(a, b));
        return b;
    }

    /** What the library already held before the push does not count. */
    @Test
    void theHistoryOfTheLibraryDoesNotCount() throws Exception {
        for (int i = 0; i < 20; i++) {
            file("n" + i, "第 " + i + " 条");
            library = commit(library);
        }
        file("new", "新的一条");
        assertNull(check(limits(1, 1, 1_000, 100), commit(library)));
    }

    /** More private lines than any index has is too much as well, so what is kept per file stays small. */
    @Test
    void aFileWithTooManyPrivateLinesIsTurnedAway() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i <= PrivateLinks.MAX_LINES; i++) lines.append("[a](conversation/").append(i).append(".md)\n");
        file("lines", lines.toString());
        Rejection found = check(Limits.DEFAULT, commit(library));
        assertEquals(Kind.TOO_MUCH, found.kind());
    }
}
