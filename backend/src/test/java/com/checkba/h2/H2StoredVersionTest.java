// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.h2.engine.Constants;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.h2.mvstore.Cursor;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.RandomAccessStore;
import org.h2.mvstore.WriteBuffer;
import org.h2.mvstore.type.BasicDataType;
import org.h2.mvstore.type.LongDataType;
import org.h2.value.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * dev-board#3130：H2 落盘时逐张表取「当前内容」，中间不拦写入，落进文件的一版就可能
 * 主表是写入前的、索引是写入后的。后端这时被强行结束，重开后 H2 回滚不干净，
 * 之后每次读都报 {@code Row "N" not found in primary index}，再开几次也不好。
 * 修法是 backend/src/main/java/org/h2/mvstore 里改过的 MVStore、MVMap（见 UPSTREAM.md）。
 *
 * <p>这里不靠碰运气：在主表与索引之间插三张小表，落盘取到小表时让另一个连接写一行，
 * 再不关库直接断开，重开检查。
 */
class H2StoredVersionTest {

    /** 改过的类只对得上这一版 H2。升级 H2 时这条会红：先按 UPSTREAM.md 重做补丁，再改这里。 */
    private static final String PATCHED_H2_VERSION = "2.3.232";

    /** 与 application-desktop.yml 的本机库地址同参数。 */
    private static final String OPTIONS = ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH"
            + ";NON_KEYWORDS=VALUE;AUTO_SERVER=FALSE;OPTIMIZE_REUSE_RESULTS=FALSE;WRITE_DELAY=100";

    @TempDir
    Path dir;

    @Test
    void patchedClassesMatchTheH2Version() {
        assertEquals(PATCHED_H2_VERSION, Constants.VERSION);
        for (Class<?> c : List.of(MVStore.class, MVMap.class, RandomAccessStore.class)) {
            String from = c.getProtectionDomain().getCodeSource().getLocation().toString();
            assertTrue(!from.endsWith("/h2-" + PATCHED_H2_VERSION + ".jar"), c + " came from the unpatched jar: " + from);
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "1,false", "2,false", "0,true", "1,true", "2,true"})
    void aWriteDuringStoreIsKeptWholeOrNotAtAll(int position, boolean commitDuringStore) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            storeWhileWriting(position, commitDuringStore, pool);
        } finally {
            pool.shutdownNow();
        }
        for (int open = 1; open <= 2; open++) {
            try (Connection c = open(); Statement s = c.createStatement()) {
                assertEquals(0, uncommittedEntries(c), "entries of a dead transaction left, open " + open);
                s.execute("set lock_timeout 200");
                List<Long> byIndex = ids(s, "select id from a use index(ai) where p = 1 order by id");
                assertEquals(ids(s, "select id from a order by id"), byIndex);
                // 同一笔事务写了 a、b 各一行：要么都在，要么都不在
                assertEquals(byIndex, ids(s, "select id from b order by id"));
            }
        }
    }

    private void storeWhileWriting(int position, boolean commitDuringStore, ExecutorService pool) throws Exception {
        try (Connection c = open(); Connection writer = open();
             Statement s = c.createStatement(); Statement w = writer.createStatement()) {
            storeWhileWriting(position, commitDuringStore, pool, c, s, writer, w);
        }
    }

    private void storeWhileWriting(int position, boolean commitDuringStore, ExecutorService pool,
                                   Connection c, Statement s, Connection writer, Statement w) throws Exception {
        MVStore store = store(c);
        store.setAutoCommitDelay(1_000_000); // 只在下面手动落盘
        // 两份回滚日志先于表建好，与真实库文件的先后一致
        s.execute("create table z0(id int)");
        c.setAutoCommit(false);
        writer.setAutoCommit(false);
        s.execute("insert into z0 values(1)");
        w.execute("insert into z0 values(2)");
        c.commit();
        writer.commit();
        c.setAutoCommit(true);

        s.execute("create table a(id bigint primary key, p bigint, t varchar(20) default 'x')");
        List<Hook> hooks = new ArrayList<>();
        List<MVMap<Long, Long>> between = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Hook hook = new Hook();
            hooks.add(hook);
            between.add(store.openMap("between" + i, new MVMap.Builder<Long, Long>()
                    .keyType(LongDataType.INSTANCE).valueType(hook).singleWriter()));
            between.get(i).append(1L, 1L);
        }
        s.execute("create index ai on a(p)");
        s.execute("create table b(id bigint primary key)");
        s.execute("insert into a(id, p) values(1, 1)");
        s.execute("insert into b values(1)");
        store.commit();

        w.execute("insert into a(id, p) values(2, 1)");
        List<Future<?>> writes = new ArrayList<>();
        hooks.get(position).onCollect = () -> {
            Future<?> write = pool.submit(() -> {
                w.execute("insert into a(id, p) values(3, 1)");
                if (commitDuringStore) {
                    w.execute("insert into b values(2)");
                    w.execute("insert into b values(3)");
                    writer.commit();
                }
                return null;
            });
            writes.add(write);
            try {
                write.get(300, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                // 修好以后写入在这里等落盘取完，属正常
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        between.get(position).append(2L, 2L);
        store.commit();
        assertEquals(1, writes.size(), "the store never reached the table between data and index");
        assertNotNull(writes.get(0));
        writes.get(0).get(20, TimeUnit.SECONDS); // 落盘完，等着的写入必须能继续
        try {
            s.execute("shutdown immediately"); // 不落盘、不关库，等于进程被强行结束
        } catch (SQLException closed) {
            // 连接随库一起断开
        }
    }

    private Connection open() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + dir.resolve("local") + OPTIONS, "sa", "");
    }

    private static MVStore store(Connection c) throws SQLException {
        return ((SessionLocal) c.unwrap(JdbcConnection.class).getSession()).getDatabase().getStore().getMvStore();
    }

    /** 刚打开、没有任何事务时，表和索引里仍标着「未提交」的条数。 */
    private static int uncommittedEntries(Connection c) throws SQLException {
        MVStore store = store(c);
        int n = 0;
        for (String name : store.getMapNames()) {
            if (name.startsWith("table.") || name.startsWith("index.")) {
                Cursor<Object, Object> cursor = store.openMap(name).cursor(null);
                while (cursor.hasNext()) {
                    cursor.next();
                    if (cursor.getValue() instanceof VersionedValue<?> v && v.getOperationId() != 0) {
                        n++;
                    }
                }
            }
        }
        return n;
    }

    private static List<Long> ids(Statement s, String sql) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                ids.add(r.getLong(1));
            }
        }
        return ids;
    }

    /** 落盘取到这张小表时（collectChangedMapRoots 会算它的内存占用）跑一次 onCollect。 */
    private static final class Hook extends BasicDataType<Long> {
        private volatile Runnable onCollect;

        @Override
        public int getMemory(Long v) {
            Runnable run = onCollect;
            if (run != null && StackWalker.getInstance().walk(f -> f.anyMatch(
                    x -> x.getMethodName().equals("collectChangedMapRoots")))) {
                onCollect = null;
                run.run();
            }
            return 24;
        }

        @Override
        public int compare(Long a, Long b) {
            return Long.compare(a, b);
        }

        @Override
        public void write(WriteBuffer buffer, Long v) {
            buffer.putLong(v);
        }

        @Override
        public Long read(ByteBuffer buffer) {
            return buffer.getLong();
        }

        @Override
        public Long[] createStorage(int size) {
            return new Long[size];
        }
    }
}
