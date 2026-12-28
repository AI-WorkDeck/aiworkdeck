// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2913: on a disk that cannot clone, a file that is rewritten while it is copied is never stored mixed. */
class Review2748FallbackProbeTest {
    private static final int SIZE = 200_000;
    @TempDir Path root;
    private Path video;
    private ProjectRepoService repo;
    private LocalVersionObjectStore store;
    private final AtomicInteger opened = new AtomicInteger();

    @BeforeEach void project() throws Exception {
        video = Files.createDirectories(root.resolve("projects/7")).resolve("synthetic.mp4");
        write(1);
        var props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        repo = new ProjectRepoService(new ProjectStorageResolver(props, null));
        store = repo.objects();
        TestCloner.off(store);
    }

    /** The reviewer's case: rewritten in place, same size, after the first part was read. */
    @Test void aRewriteDuringTheCopyStoresTheCompleteNewFile() throws Exception {
        long before = longAgo();
        duringCopy(1, () -> write(2));
        var object = store.putFile(7, video);
        assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())));
        assertTrue(Files.getLastModifiedTime(video).toMillis() > before);
        assertEquals(List.of(object), store.list(7), "the mixed copy is not kept");
        noLeftovers();
    }

    /** The writer keeps the size and puts the time back, so only a second reading can tell. */
    @Test void aRewriteWithTheSameSizeAndTimeIsSeenWhateverTheTime() throws Exception {
        for (long offset : new long[]{60_000, 0, -3_600_000}) {
            write(1);
            FileTime time = FileTime.fromMillis(System.currentTimeMillis() + offset);
            Files.setLastModifiedTime(video, time);
            opened.set(0);
            duringCopy(1, () -> { write(2); Files.setLastModifiedTime(video, time); });
            var object = store.putFile(7, video);
            assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())), "offset " + offset);
            assertEquals(List.of(object), store.list(7), "the mixed copy is not kept");
            store.deleteProject(7);
        }
    }

    /** Really deleted and created again as another file, with the same size and time. */
    @Test void aFileDeletedAndCreatedAgainDuringTheCopyIsStoredComplete() throws Exception {
        FileTime time = FileTime.fromMillis(longAgo());
        Object firstKey = Files.readAttributes(video, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        duringCopy(1, () -> {
            Files.delete(video);
            write(2);
            Files.setLastModifiedTime(video, time);
        });
        var object = store.putFile(7, video);
        assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())));
        assertEquals(List.of(object), store.list(7));
        if (firstKey != null) {
            assertNotEquals(firstKey, Files.readAttributes(video, java.nio.file.attribute.BasicFileAttributes.class).fileKey());
            assertEquals(3, opened.get(), "the first copy is dropped at once, without reading the file again");
        }
        noLeftovers();
    }

    /** The same, at the moment when the name does not exist. */
    @Test void aFileThatIsMissingForAMomentIsStoredComplete() throws Exception {
        store.setOpenerForTest(file -> {
            if (opened.incrementAndGet() == 1) {
                Files.delete(file);
                try { return Files.newInputStream(file); }
                finally { write(2); }
            }
            return Files.newInputStream(file);
        });
        var object = store.putFile(7, video);
        assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())));
    }

    /** A new file is small when the save looks for new files, and large and still being written when git reads it. */
    @Test void aNewFileThatGrowsAfterTheSaveLookedAtItIsStoredComplete() throws Exception {
        repo.init(7, "Tester", "tester@example.test");
        var before = store.list(7);
        Path growing = Files.write(video.resolveSibling("growing.bin"), new byte[4]);
        try (var git = repo.open(7)) {
            VersionObjectFilters.install(git, store, 7, 1024);
            VersionObjectFilters.addNewFiles(git, List.of("growing.bin"));
            Files.write(growing, filled(1));
            store.setOpenerForTest(file -> { opened.incrementAndGet(); return Files.newInputStream(file); });
            var pointer = VersionObjectPointer.parse(clean(git, growing, () -> Files.write(growing, filled(2))));
            assertTrue(opened.get() > 0, "the protected copy is used");
            assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, pointer.sha256())));
            assertEquals(before.size() + 1, store.list(7).size());
        }
    }

    /** A large file that appears even later has no rule of its own. It is refused, not copied without the check. */
    @Test void aLargeFileTheSaveNeverLookedAtIsRefused() throws Exception {
        repo.init(7, "Tester", "tester@example.test");
        var before = store.list(7);
        for (String name : List.of("late.bin", "late.mp4")) {
            Path late = Files.write(video.resolveSibling(name), filled(1));
            try (var git = repo.open(7)) {
                VersionObjectFilters.install(git, store, 7, 1024);
                var failure = assertThrows(VersionException.class, () -> clean(git, late, () -> {}));
                assertEquals(VersionException.KIND_FILE_CHANGING, failure.getKind());
            }
            assertEquals(before, store.list(7));
            assertArrayEquals(filled(1), repo.readBlobAtCommit(7, save(), name), "the next save has it");
            before = store.list(7);
        }
    }

    /** Every new file must be found by its own rule, or its save would be refused each time. */
    @Test void newLargeFilesWithUnusualNamesAreSaved() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(repo, "maxTrackedFileSizeBytes", 1024L);
        repo.init(7, "Tester", "tester@example.test");
        var names = List.of("案卷/证据 (1).bin", "e\u0301te\u0301.bin", "a[1]b.bin", "#x.bin", "!y.bin", " z .bin",
                "Film.MP4", "end ", "a]b{c}.bin", ".hidden/deep/er.bin");
        for (int i = 0; i < names.size(); i++) {
            Path file = video.resolveSibling(names.get(i));
            Files.createDirectories(file.getParent());
            Files.write(file, filled(10 + i));
        }
        save();
        assertEquals(0, repo.pendingChanges(7).size());
        assertTrue(store.list(7).size() >= names.size(), "all are in the object store");
    }

    /** What git does with a file while saving: the filter its rules name, fed with the open file. */
    private static byte[] clean(org.eclipse.jgit.lib.Repository git, Path file, Change change) throws Exception {
        String filter = null;
        try (var walk = new org.eclipse.jgit.treewalk.TreeWalk(git)) {
            walk.addTree(new org.eclipse.jgit.treewalk.FileTreeIterator(git));
            walk.setRecursive(true);
            while (walk.next()) {
                if (walk.getPathString().equals(file.getFileName().toString())) filter = walk.getAttributes().getValue("filter");
            }
        }
        String command = git.getConfig().getString("filter", filter, "clean");
        var out = new java.io.ByteArrayOutputStream();
        try (InputStream in = changing(Files.newInputStream(file), change)) {
            VersionObjectFilters.staging(() ->
                    org.eclipse.jgit.attributes.FilterCommandRegistry.createFilterCommand(command, git, in, out).run());
        }
        return out.toByteArray();
    }

    @Test void aFileThatNeverStopsChangingIsNotStoredAndTheUserIsTold() throws Exception {
        repo.init(7, "Tester", "tester@example.test");
        String head = repo.resolveRef(7, "HEAD");
        var objects = store.list(7);
        write(2);
        longAgo();
        duringCopy(Integer.MAX_VALUE, () -> {   // an older time, so that each attempt opens the file once
            write(3 + opened.get());
            Files.setLastModifiedTime(video, FileTime.fromMillis(System.currentTimeMillis() - 60_000L * opened.get()));
        });

        var failure = assertThrows(VersionException.class, this::save);
        String shown = VersionException.userMessage(failure, "generic");
        assertTrue(shown.contains("synthetic.mp4"), shown);
        assertEquals(VersionException.KIND_FILE_CHANGING, VersionException.surfaceActionable(failure).getKind());
        assertEquals(3, opened.get(), "three attempts, then stop");
        assertEquals(head, repo.resolveRef(7, "HEAD"));
        assertEquals(objects, store.list(7));
        assertArrayEquals(filled(1), repo.readBlobAtCommit(7, head, "synthetic.mp4"));
        noLeftovers();

        store.setOpenerForTest(Files::newInputStream);   // the other program has finished
        assertArrayEquals(Files.readAllBytes(video), repo.readBlobAtCommit(7, save(), "synthetic.mp4"));
    }

    /** A real second writer, without any hook in the copy. Every state it leaves has one value in all bytes. */
    @Test void aRealWriterAtTheSameTimeNeverLeavesAMixedVersion() throws Exception {
        int size = 8 << 20;
        Files.write(video, new byte[size]);
        var stop = new AtomicBoolean();
        var rounds = new AtomicInteger();
        var problem = new Throwable[1];
        Thread writer = new Thread(() -> {
            try (var channel = Files.newByteChannel(video, StandardOpenOption.WRITE)) {
                while (!stop.get()) {
                    byte[] next = new byte[size];
                    Arrays.fill(next, (byte) rounds.incrementAndGet());
                    channel.position(0).write(ByteBuffer.wrap(next));
                    Thread.sleep(rounds.get() % 40);   // sometimes long enough for a copy, sometimes not
                }
            } catch (Throwable t) { problem[0] = t; }
        });
        writer.start();
        int stored = 0, refused = 0;
        try {
            for (int i = 0; i < 40; i++) {
                try {
                    byte[] bytes = Files.readAllBytes(store.path(7, store.putFile(7, video).sha256()));
                    stored++;
                    assertEquals(size, bytes.length);
                    for (byte b : bytes) if (b != bytes[0]) fail("a mixed version was stored");
                } catch (VersionException e) {
                    assertEquals(VersionException.KIND_FILE_CHANGING, e.getKind());
                    refused++;
                }
            }
        } finally {
            stop.set(true);
            writer.join();
        }
        assertNull(problem[0]);
        assertTrue(rounds.get() > 1, "the writer must really have run");
        System.out.println("EVIDENCE stored=" + stored + " refused=" + refused + " rewrites=" + rounds);
        assertArrayEquals(Files.readAllBytes(video), Files.readAllBytes(store.path(7, store.putFile(7, video).sha256())));
        noLeftovers();
    }

    private interface Change { void run() throws IOException; }

    /** Changes the file after the first part was read, in the first {@code times} readings. */
    private void duringCopy(int times, Change change) {
        store.setOpenerForTest(file -> {
            boolean disturb = opened.incrementAndGet() <= times;
            InputStream in = Files.newInputStream(file);
            return disturb ? changing(in, change) : in;
        });
    }

    private static InputStream changing(InputStream in, Change change) {
        return new FilterInputStream(in) {
            private boolean changed;
            @Override public int read(byte[] bytes, int off, int len) throws IOException {
                int n = super.read(bytes, off, Math.min(len, 8192));
                if (!changed && n > 0) { changed = true; change.run(); }
                return n;
            }
        };
    }

    private void write(int value) throws IOException { Files.write(video, filled(value)); }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[SIZE];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private long longAgo() throws IOException {
        long time = System.currentTimeMillis() - 3_600_000;
        Files.setLastModifiedTime(video, FileTime.fromMillis(time));
        return time;
    }

    private String save() { return repo.commitAll(7, "save", "auto", null, "Tester", "tester@example.test"); }

    private void noLeftovers() throws IOException {
        try (var files = Files.walk(store.projectRoot(7))) {
            assertEquals(List.of(), files.filter(f -> f.getFileName().toString().startsWith(".incoming")).toList());
        }
    }
}
