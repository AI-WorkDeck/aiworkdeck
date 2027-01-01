// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.h2.mvstore.FileStore;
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
     * 重开后一次提交也没有时，正常退出也要把作废的记录清掉，否则以后每次启动都要读完整个文件。
     */
    @ParameterizedTest
    @ValueSource(ints = {7, 12, 14})
    void normalCloseSoonAfterAStopOpensAgain(int seed) throws IOException {
        List<String> lost = new ArrayList<>();
        List<Stop> all = stopsWhileCommittingAndMovingChunks(seed);
        for (int i = 0; i < all.size() * 3; i++) {
            put(STOPPED, all.get(i / 3).file);
            int commits = List.of(0, 1, COMMITS).get(i % 3);
            int last;
            try (Opened s = new Opened(STOPPED)) {
                last = s.last();
                for (int n = 0; n < commits; n++) {
                    s.commit(++last, 1);
                }
                s.store.close();
            }
            for (int again = 0; again < 5; again++) {
                try (Opened s = new Opened(STOPPED)) {
                    if (s.last() != last) {
                        lost.add("stop " + i / 3 + ", " + commits + " commits: opened commit " + s.last() + " of " + last);
                    }
                    if (((RandomAccessStore) s.store.getFileStore()).isRepairNeeded()) {
                        lost.add("stop " + i / 3 + ", " + commits + " commits: still to be corrected");
                    }
                    s.commit(++last, 1);
                    s.store.close();
                } catch (MVStoreException e) {
                    lost.add("stop " + i / 3 + ", " + commits + " commits: " + e.getMessage());
                    break;
                }
            }
        }
        assertEquals(List.of(), lost, "of " + all.size() + " stops");
    }

    /** 正常关好的文件里有作废记录，再启动时写完第一块就停：文件头还是上一次的，内容已经多了一次提交。 */
    @Test
    void aCommitNotYetInTheHeaderIsKeptWhenTheFileListsAChunkThatIsGone() throws Exception {
        closeNormallyListingAChunkThatIsGone();
        try (Opened s = new Opened("recordstops:" + FILE)) {
            recording = true;
            s.commit(COMMITS + 1, 1);
            recording = false;
        }
        put(STOPPED, stops.get(0).file);
        try (Opened s = new Opened(STOPPED)) {
            assertEquals(COMMITS + 1, s.last());
        }
    }

    /** 正常关好的文件里有作废记录，最新内容又缺了一块：宁可打不开，也不悄悄打开更旧的。 */
    @Test
    void anOlderVersionIsNotOpenedWhenTheFileListsAChunkThatIsGone() throws Exception {
        byte[] file = closeNormallyListingAChunkThatIsGone();
        put(STOPPED, file);
        try (Opened s = new Opened(STOPPED)) {
            assertEquals(COMMITS, s.last());
        }
        int lost = file.length;
        for (int block = 2 * 4096; block < file.length; block += 4096) {
            String header = new String(file, block, 100, StandardCharsets.ISO_8859_1);
            if (header.startsWith("chunk:" + Integer.toHexString(COMMITS - 1) + ",")) {
                lost = block;
            }
        }
        Arrays.fill(file, lost, lost + 4096, (byte) 0);
        put(STOPPED, file);
        MVStoreException e = assertThrows(MVStoreException.class, () -> new Opened(STOPPED).close());
        assertTrue(e.getMessage().contains("can not be opened, only"), e.getMessage());
    }

    private static byte[] closeNormallyListingAChunkThatIsGone() throws Exception {
        FileUtils.delete(FILE);
        try (Opened s = new Opened(FILE)) {
            // 先放满，后面每次提交只改其中一页：倒数第二次写的那一块因此一直用得着
            s.commit(1, 2000);
            for (int n = 2; n < COMMITS; n++) {
                s.commit(n, 1);
            }
            Field layout = FileStore.class.getDeclaredField("layout");
            layout.setAccessible(true);
            @SuppressWarnings("unchecked")
            MVMap<String, String> chunks = (MVMap<String, String>) layout.get(s.store.getFileStore());
            String there = chunks.get("chunk." + Integer.toHexString(COMMITS / 2));
            chunks.put("chunk.3ff", "chunk:3ff," + there.replaceFirst(".*(block:[0-9a-f]+).*", "$1")
                    + ",len:1,pages:1,livePages:0,max:600,liveMax:0,map:2,root:ffc0000029d6,time:1,"
                    + "unused:2,unusedAtVersion:2,version:1,toc:601,occupancy:01");
            s.commit(COMMITS, 1);
            s.store.close(0);
        }
        try (FileChannel c = FileUtils.open(FILE, "r")) {
            ByteBuffer all = ByteBuffer.allocate((int) c.size());
            while (all.hasRemaining() && c.read(all, all.position()) > 0) {
                // 读满为止
            }
            return all.array();
        }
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
