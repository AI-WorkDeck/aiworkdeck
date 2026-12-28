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
import java.nio.file.NoSuchFileException;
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

    /** The writer puts the time back, so only the second reading of a file that was changed just now can tell. */
    @Test void aRewriteWithTheSameTimeIsSeenWhenTheFileWasChangedJustNow() throws Exception {
        FileTime now = FileTime.fromMillis(System.currentTimeMillis() + 60_000);
        Files.setLastModifiedTime(video, now);
        duringCopy(1, () -> { write(2); Files.setLastModifiedTime(video, now); });
        var object = store.putFile(7, video);
        assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())));
        assertEquals(List.of(object), store.list(7));
    }

    @Test void aFileRemovedAndWrittenAgainIsStoredComplete() throws Exception {
        longAgo();
        store.setOpenerForTest(file -> {
            if (opened.incrementAndGet() == 1) { write(2); longAgo(); throw new NoSuchFileException(file.toString()); }
            return Files.newInputStream(file);
        });
        var object = store.putFile(7, video);
        assertArrayEquals(filled(2), Files.readAllBytes(store.path(7, object.sha256())));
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
            return !disturb ? in : new FilterInputStream(in) {
                private boolean changed;
                @Override public int read(byte[] bytes, int off, int len) throws IOException {
                    int n = super.read(bytes, off, Math.min(len, 8192));
                    if (!changed && n > 0) { changed = true; change.run(); }
                    return n;
                }
            };
        });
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
