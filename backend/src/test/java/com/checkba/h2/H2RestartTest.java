// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.h2.mvstore.RandomAccessStore;
import org.h2.store.fs.FileBaseDefault;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;
import org.h2.store.fs.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 后端被强行结束后再启动，打开的必须是文件里最后一次写完的内容（dev-board#3130）。
 * 修法是 backend/src/main/java/org/h2/mvstore/RandomAccessStore.java（见 UPSTREAM.md）。
 *
 * <p>记下 H2 的每一次写入，逐一当作停在那里，再重开检查。
 */
class H2RestartTest {

    private static final String FILE = "memFS:restart.mv.db";
    private static final String STOPPED = "memFS:stopped.mv.db";
    private static final int COMMITS = 30;
    private static final int STILL = 600;
    private static final int TABLES = 0x50;
    private static final int ROUNDS = 25;

    /** H2 按类名自建文件对象，只能用静态字段交回。 */
    private static final List<Stop> stops = new ArrayList<>();
    private static boolean recording;
    private static int finished;

    private final Recorder recorder = new Recorder();

    @BeforeEach
    void register() {
        stops.clear();
        finished = 0;
        FilePath.register(recorder);
    }

    @AfterEach
    void unregister() {
        FilePath.unregister(recorder);
        FileUtils.delete(FILE);
        FileUtils.delete(STOPPED);
    }

    /** 一边提交一边整理文件。种子是挑过的：16、20 在没改过的 RandomAccessStore 上是红的，2 在三个类都没改过时是红的。 */
    @ParameterizedTest
    @ValueSource(ints = {2, 16, 20})
    void restartKeepsEveryFinishedCommit(int seed) throws IOException {
        List<String> lost = new ArrayList<>();
        List<Stop> all = stopsWhileCommittingAndMovingChunks(seed);
        for (int i = 0; i < all.size(); i++) {
            put(STOPPED, all.get(i).file);
            try (Opened again = new Opened(STOPPED)) {
                if (again.last() < all.get(i).finished) {
                    lost.add("stop " + i + ": opened commit " + again.last() + " of " + all.get(i).finished);
                }
            }
        }
        assertEquals(List.of(), lost, "of " + all.size() + " stops");
    }

    @Test
    void secondStopKeepsCommitsMadeSinceTheFirst() throws IOException {
        int last = stopWhileMovingChunks();
        List<String> lost = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            put(STOPPED, stops.get(i).file);
            try (Opened s = new Opened(STOPPED)) {
                for (int n = 1; n <= COMMITS; n++) {
                    s.commit(last + n, n % 3 == 1 ? 60 : 0);
                }
            }
            try (Opened s = new Opened(STOPPED)) {
                if (s.last() != last + COMMITS) {
                    lost.add("stop " + i + ": opened commit " + s.last() + " of " + (last + COMMITS));
                }
            }
        }
        assertEquals(List.of(), lost);
    }

    /**
     * 强停在整理文件的途中，重开后很快又正常退出：作废的块还记在位置表里，它原来的位置已经给了别的块。
     * 种子是挑过的：没有 RandomAccessStore.chunksOverlap() 时，每个都有一些停点从此打不开。
     */
    @ParameterizedTest
    @ValueSource(ints = {7, 12, 14})
    void normalCloseSoonAfterAStopOpensAgain(int seed) throws IOException {
        List<String> lost = new ArrayList<>();
        List<Stop> all = stopsWhileCommittingAndMovingChunks(seed);
        for (int i = 0; i < all.size(); i++) {
            put(STOPPED, all.get(i).file);
            int last;
            try (Opened s = new Opened(STOPPED)) {
                last = s.last();
                for (int n = 0; n < COMMITS; n++) {
                    s.commit(++last, 1);
                }
                s.store.close();
            }
            for (int again = 0; again < 5; again++) {
                try (Opened s = new Opened(STOPPED)) {
                    if (s.last() != last) {
                        lost.add("stop " + i + ": opened commit " + s.last() + " of " + last);
                    }
                    s.commit(++last, 1);
                    s.store.close();
                } catch (MVStoreException e) {
                    lost.add("stop " + i + ": " + e.getMessage());
                    break;
                }
            }
        }
        assertEquals(List.of(), lost, "of " + all.size() + " stops");
    }

    /**
     * 数量和先后是挑过的：又大又一直不改的那一块会先被搬到文件尾，块位置表有一页也存在它里面，
     * 而且排在它自己那一条之前。改这些数之前，先确认没改过的 RandomAccessStore 在这里仍然是红的。
     * 返回最后一次提交的编号。
     */
    private int stopWhileMovingChunks() throws IOException {
        FileUtils.delete(FILE);
        int n = 0;
        try (Opened s = new Opened("recordstops:" + FILE)) {
            while (n < TABLES) {
                s.store.<Integer, Integer>openMap("table" + n).put(n, n);
                s.commit(++n, 0);
            }
            s.commit(++n, 0);
            MVMap<Integer, String> still = s.store.openMap("still");
            for (int i = 0; i < STILL; i++) {
                still.put(i, text(new Random(i)));
            }
            s.commit(++n, 0);
            for (int i = 0; i < 5; i++) {
                s.commit(++n, 60);
            }
            s.store.setRetentionTime(0);
            recording = true;
            s.moveChunks();
            recording = false;
        }
        assertFalse(stops.isEmpty(), "compacting moved nothing");
        return n;
    }

    private static List<Stop> stopsWhileCommittingAndMovingChunks(int seed) {
        Random random = new Random(seed);
        int n = 0;
        try (Opened s = new Opened("recordstops:" + FILE)) {
            s.store.setRetentionTime(0);
            for (int round = 0; round < ROUNDS; round++) {
                recording = true;
                for (int i = random.nextInt(4); i >= 0; i--) {
                    s.commit(++n, random.nextInt(4));
                    finished = n;
                }
                if (random.nextInt(8) == 0) {
                    s.moveChunks();
                }
                recording = false;
            }
        }
        return stops;
    }

    private static String text(Random random) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            text.append(Long.toHexString(random.nextLong()));
        }
        return text.toString();
    }

    private static void put(String file, byte[] image) throws IOException {
        FileUtils.delete(file);
        try (FileChannel c = FileUtils.open(file, "rw")) {
            ByteBuffer b = ByteBuffer.wrap(image);
            while (b.hasRemaining()) {
                c.write(b);
            }
        }
    }

    private record Stop(byte[] file, int finished) {
    }

    /** 关闭等于进程被强行结束：不落盘、不整理。 */
    private static final class Opened implements AutoCloseable {
        final MVStore store;

        Opened(String file) {
            store = new MVStore.Builder().fileName(file).autoCommitDisabled().open();
        }

        void commit(int n, int rows) {
            MVMap<Integer, String> busy = store.openMap("busy");
            Random random = new Random(n);
            for (int i = 0; i < rows; i++) {
                busy.put(random.nextInt(300), text(random));
            }
            store.<String, Integer>openMap("last").put("n", n);
            store.commit();
        }

        void moveChunks() {
            ((RandomAccessStore) store.getFileStore()).compactMoveChunks(100, Long.MAX_VALUE, store);
        }

        int last() {
            Integer n = store.<String, Integer>openMap("last").get("n");
            return n == null ? 0 : n;
        }

        @Override
        public void close() {
            store.closeImmediately();
        }
    }

    /** 整理文件时，每写一次就留一份当时的文件。 */
    public static final class Recorder extends FilePathWrapper {
        @Override
        public String getScheme() {
            return "recordstops";
        }

        @Override
        public FileChannel open(String mode) throws IOException {
            FileChannel c = getBase().open(mode);
            return new FileBaseDefault() {
                @Override
                public long size() throws IOException {
                    return c.size();
                }

                @Override
                public int read(ByteBuffer dst, long position) throws IOException {
                    return c.read(dst, position);
                }

                @Override
                public int write(ByteBuffer src, long position) throws IOException {
                    int n = c.write(src, position);
                    keep();
                    return n;
                }

                @Override
                protected void implTruncate(long size) throws IOException {
                    c.truncate(size);
                    keep();
                }

                @Override
                public void force(boolean metaData) throws IOException {
                    c.force(metaData);
                }

                @Override
                public FileLock tryLock(long position, long size, boolean shared) throws IOException {
                    return c.tryLock(position, size, shared);
                }

                @Override
                protected void implCloseChannel() throws IOException {
                    c.close();
                }

                private void keep() throws IOException {
                    if (recording) {
                        ByteBuffer all = ByteBuffer.allocate((int) c.size());
                        while (all.hasRemaining() && c.read(all, all.position()) > 0) {
                            // 读满为止
                        }
                        stops.add(new Stop(all.array(), finished));
                    }
                }
            };
        }
    }
}
