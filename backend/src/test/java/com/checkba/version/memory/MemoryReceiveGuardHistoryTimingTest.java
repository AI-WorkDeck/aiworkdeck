// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.memory;

import org.eclipse.jgit.api.Git;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Checking a push does not read the whole history again each time: after the first check of a repository, a push
 * of one new version only reads that version. Counted, not timed: the check opens the objects of every version it
 * reads, so the objects a check opens are a count of the versions it read plus a few.
 */
class MemoryReceiveGuardHistoryTimingTest {

    private static final int VERSIONS = 1000;
    private static final int PROJECT_FILES = 50;
    private static final int PUSHES = 9;
    /** Objects a check of one new version opens: the commits, trees and files of that version and the one before. */
    private static final int FEW = 30;

    @TempDir Path dir;

    @Test
    void aPushOfOneVersionDoesNotReadTheWholeHistoryAgain() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call()) {
            Repository repo = git.getRepository();
            AtomicInteger opened = new AtomicInteger();
            Repository counted = spy(repo);
            doAnswer(inv -> {
                ObjectReader reader = spy((ObjectReader) inv.callRealMethod());
                doAnswer(open -> {
                    opened.incrementAndGet();
                    return open.callRealMethod();
                }).when(reader).open(any(AnyObjectId.class), anyInt());
                return reader;
            }).when(counted).newObjectReader();
            History h = new History(repo);
            ObjectId base = null, tip = null;
            for (int i = 0; i < VERSIONS; i++) {
                tip = h.next();
                if (i == VERSIONS - 2) base = tip;
            }
            assertNull(MemoryReceiveGuard.privateChange(counted, tip, List.of(base)));
            int first = opened.getAndSet(0);
            assertTrue(first >= VERSIONS, "the first check reads the whole history: " + first);
            for (int p = 1; p <= PUSHES; p++) {
                ObjectId known = tip;
                tip = h.next();
                assertNull(MemoryReceiveGuard.privateChange(counted, tip, List.of(known)));
                int later = opened.getAndSet(0);
                assertTrue(later <= FEW, "push " + p + " reads only what is new: " + later);
            }
        }
    }

    /** A linear history: a note of one conversation that never changes and project notes that change one at a time. */
    private static final class History {
        final Repository repo;
        final String conversation = UUID.randomUUID().toString();
        final String[] names = new String[PROJECT_FILES];
        final ObjectId[] blobs = new ObjectId[PROJECT_FILES];
        final ObjectId conversationBlob;
        ObjectId parent;
        int n;

        History(Repository repo) throws Exception {
            this.repo = repo;
            try (ObjectInserter ins = repo.newObjectInserter()) {
                conversationBlob = ins.insert(Constants.OBJ_BLOB, note(conversation, "conversation", "只属于一次对话"));
                for (int i = 0; i < PROJECT_FILES; i++) names[i] = UUID.randomUUID() + ".md";
                Arrays.sort(names);
                for (int i = 0; i < PROJECT_FILES; i++) {
                    blobs[i] = ins.insert(Constants.OBJ_BLOB, note(names[i].replace(".md", ""), "project", "第 0 版"));
                }
                ins.flush();
            }
        }

        ObjectId next() throws Exception {
            try (ObjectInserter ins = repo.newObjectInserter()) {
                int changed = n % PROJECT_FILES;
                blobs[changed] = ins.insert(Constants.OBJ_BLOB,
                        note(names[changed].replace(".md", ""), "project", "第 " + n + " 版"));
                TreeFormatter project = new TreeFormatter();
                for (int i = 0; i < PROJECT_FILES; i++) project.append(names[i], FileMode.REGULAR_FILE, blobs[i]);
                TreeFormatter conv = new TreeFormatter();
                conv.append(conversation + ".md", FileMode.REGULAR_FILE, conversationBlob);
                TreeFormatter root = new TreeFormatter();
                root.append("conversation", FileMode.TREE, ins.insert(conv));
                root.append("project", FileMode.TREE, ins.insert(project));
                CommitBuilder c = new CommitBuilder();
                c.setTreeId(ins.insert(root));
                if (parent != null) c.setParentId(parent);
                PersonIdent who = new PersonIdent("test", "test@example.com", 1_000_000L + n * 1000L, 0);
                c.setAuthor(who);
                c.setCommitter(who);
                c.setMessage("v" + n);
                parent = ins.insert(c);
                ins.flush();
                n++;
                return parent;
            }
        }
    }

    private static byte[] note(String uid, String scope, String body) {
        return ("---\nuid: " + uid + "\nscope: " + scope + "\n---\n" + body + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
