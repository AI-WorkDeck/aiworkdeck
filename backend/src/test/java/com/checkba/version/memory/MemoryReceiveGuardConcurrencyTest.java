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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Two checks of the same repository that run at the same time both keep what they found. The first check is held
 * after it has looked at what was remembered, either before it reads the library's own history or before it reads what
 * is pushed; the second runs to the end meanwhile.
 */
class MemoryReceiveGuardConcurrencyTest {

    @TempDir Path dir;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoChecksAtOnceBothKeepWhatTheyFound(boolean heldBeforeTheLibraryIsRead) throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call()) {
            Repository repo = git.getRepository();
            String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
            String shared = "project/" + UUID.randomUUID() + ".md";
            ObjectId library = commit(repo, null, shared);
            // two pushes, each with a note of one conversation; both are turned away, so neither becomes a ref
            ObjectId pushOne = commit(repo, library, shared, "conversation/" + first + ".md");
            ObjectId pushTwo = commit(repo, library, shared, "conversation/" + second + ".md");

            CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
            AtomicBoolean once = new AtomicBoolean();
            Repository slow = spy(repo);
            ObjectId heldAt = repo.resolve((heldBeforeTheLibraryIsRead ? library : pushOne).name() + "^{tree}");
            doAnswer(inv -> {
                ObjectReader reader = spy((ObjectReader) inv.callRealMethod());
                doAnswer(open -> {
                    if (heldAt.equals(open.getArgument(0)) && once.compareAndSet(false, true)) {
                        held.countDown();
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                    }
                    return open.callRealMethod();
                }).when(reader).open(any(AnyObjectId.class), anyInt());
                return reader;
            }).when(slow).newObjectReader();

            CompletableFuture<String> one = CompletableFuture.supplyAsync(() -> {
                try {
                    return MemoryReceiveGuard.privateChange(slow, pushOne, List.of(library));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertTrue(held.await(30, TimeUnit.SECONDS), "the first check has started");
            assertEquals("conversation/" + second + ".md", MemoryReceiveGuard.privateChange(repo, pushTwo, List.of(library)));
            release.countDown();
            assertEquals("conversation/" + first + ".md", one.get(30, TimeUnit.SECONDS));

            // a later push names each of those notes as a project note; what either check found still counts
            ObjectId asFirst = commit(repo, library, shared, "project/" + first + ".md");
            assertEquals("project/" + first + ".md", MemoryReceiveGuard.privateChange(repo, asFirst, List.of(library)));
            ObjectId asSecond = commit(repo, library, shared, "project/" + second + ".md");
            assertEquals("project/" + second + ".md", MemoryReceiveGuard.privateChange(repo, asSecond, List.of(library)));
        }
    }

    /** A commit on {@code parent} whose tree holds exactly {@code paths}, each a note with the scope of its folder. */
    private static ObjectId commit(Repository repo, ObjectId parent, String... paths) throws Exception {
        try (ObjectInserter ins = repo.newObjectInserter()) {
            Map<String, TreeFormatter> folders = new TreeMap<>();
            for (String path : new TreeSet<>(List.of(paths))) {
                String folder = path.substring(0, path.indexOf('/'));
                String name = path.substring(folder.length() + 1);
                ObjectId blob = ins.insert(Constants.OBJ_BLOB, ("---\nuid: " + name.replace(".md", "") + "\nscope: "
                        + folder + "\n---\n普通的一条\n").getBytes(StandardCharsets.UTF_8));
                folders.computeIfAbsent(folder, f -> new TreeFormatter()).append(name, FileMode.REGULAR_FILE, blob);
            }
            TreeFormatter root = new TreeFormatter();
            for (Map.Entry<String, TreeFormatter> f : folders.entrySet()) {
                root.append(f.getKey(), FileMode.TREE, ins.insert(f.getValue()));
            }
            CommitBuilder c = new CommitBuilder();
            c.setTreeId(ins.insert(root));
            if (parent != null) c.setParentId(parent);
            PersonIdent who = new PersonIdent("test", "test@example.com", 1_000_000L, 0);
            c.setAuthor(who);
            c.setCommitter(who);
            c.setMessage("v");
            ObjectId id = ins.insert(c);
            ins.flush();
            return id;
        }
    }
}
