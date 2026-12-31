// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.memory;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checking a push does not read the whole history again each time: after the first check of a repository, a push
 * of one new version only reads that version. Rough timing on a made-up repository with a few thousand versions.
 */
class MemoryReceiveGuardHistoryTimingTest {

    private static final int VERSIONS = 3000;
    private static final int PROJECT_FILES = 50;
    private static final int PUSHES = 9;

    @TempDir Path warmDir;
    @TempDir Path dir;

    @Test
    void aPushOfOneVersionDoesNotReadTheWholeHistoryAgain() throws Exception {
        measure(warmDir, 300);   // warm up the code paths on another repository
        long[] times = measure(dir, VERSIONS);
        long full = times[0];
        long[] later = Arrays.copyOfRange(times, 1, times.length);
        Arrays.sort(later);
        long median = later[later.length / 2];
        System.out.printf("history check over %d versions: first %.2f ms, later pushes median %.2f ms (all later: %s)%n",
                VERSIONS, full / 1e6, median / 1e6, Arrays.toString(Arrays.stream(later).mapToObj(t -> String.format("%.2f", t / 1e6)).toArray()));
        assertTrue(median * 5 < full, "later pushes " + median + " ns against the first " + full + " ns");
    }

    /** Builds a history, checks it once whole, then checks {@link #PUSHES} pushes of one new version each. */
    private static long[] measure(Path at, int versions) throws Exception {
        try (Git git = Git.init().setDirectory(at.toFile()).setInitialBranch("master").call()) {
            Repository repo = git.getRepository();
            History h = new History(repo);
            ObjectId base = null, tip = null;
            for (int i = 0; i < versions; i++) {
                tip = h.next();
                if (i == versions - 2) base = tip;
            }
            long[] times = new long[PUSHES + 1];
            long start = System.nanoTime();
            assertNull(MemoryReceiveGuard.privateChange(repo, tip, List.of(base)));
            times[0] = System.nanoTime() - start;
            for (int p = 1; p <= PUSHES; p++) {
                ObjectId known = tip;
                tip = h.next();
                start = System.nanoTime();
                assertNull(MemoryReceiveGuard.privateChange(repo, tip, List.of(known)));
                times[p] = System.nanoTime() - start;
            }
            return times;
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
