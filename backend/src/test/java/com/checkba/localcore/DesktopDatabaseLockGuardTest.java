// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** S2b (dev-board#2075): the desktop H2 file without AUTO_SERVER, held by a real second JVM. */
class DesktopDatabaseLockGuardTest {
    /** The desktop URL options from application-desktop.yml. */
    static final String OPTIONS = ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;AUTO_SERVER=FALSE;OPTIMIZE_REUSE_RESULTS=FALSE;WRITE_DELAY=100";

    @TempDir Path dir;
    private final List<Process> holders = new ArrayList<>();

    @AfterEach void stopHolders() {
        holders.forEach(Process::destroyForcibly);
    }

    @Test void desktopProfileNoLongerStartsAnH2Server() throws Exception {
        String yml = Files.readString(Path.of("src/main/resources/application-desktop.yml"));
        String url = yml.lines().filter(l -> l.trim().startsWith("url: jdbc:h2:file:")).findFirst().orElseThrow();
        assertTrue(url.endsWith(OPTIONS), url);
        assertFalse(yml.contains("AUTO_SERVER=TRUE"), "AUTO_SERVER=TRUE opens an H2 TCP server (sa, empty password)");
    }

    @Test void freeDatabaseIsTakenAtOnceAndRecordsItsOwner() throws Exception {
        Path db = createDatabase();
        var self = DesktopDatabaseLockGuard.Owner.self();
        long start = System.nanoTime();
        DesktopDatabaseLockGuard.acquire(db, self, Duration.ofSeconds(5));
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000);
        assertEquals(self, DesktopDatabaseLockGuard.readOwner(db).orElseThrow());
    }

    @Test void afterKillDashNineTheDatabaseReopensWithoutWaitingAndKeepsCommittedRows() throws Exception {
        Path db = createDatabase();
        Process holder = hold(db, -1);
        // H2 MVStore writes commits from a background writer (~0.5–1 s). A commit younger than that is
        // lost on kill -9 with either AUTO_SERVER setting (storage engine, not the lock); model an older one.
        Thread.sleep(1500);
        holder.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        long start = System.nanoTime();
        DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofSeconds(5));
        assertEquals(1, rows(db));
        long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        // AUTO_SERVER=TRUE waited ~2.5–3.5 s here for local.lock.db to age out.
        assertTrue(ms < 1500, "reopen took " + ms + " ms");
        assertFalse(Files.exists(dir.resolve("local.lock.db")));
    }

    @Test void waitsForAnOldBackendThatIsStillClosing() throws Exception {
        Path db = createDatabase();
        Process holder = hold(db, 1500);
        assertTrue(DesktopDatabaseLockGuard.heldElsewhere(db));
        long start = System.nanoTime();
        DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofSeconds(15));
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 500);
        assertTrue(holder.waitFor(10, TimeUnit.SECONDS));
        assertEquals(1, rows(db));
    }

    @Test void stopsAnOrphanedBackendGracefullyThenTakesTheDatabase() throws Exception {
        Path db = createDatabase();
        Process holder = hold(db, -1);
        record(db, holder, deadPid());
        DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofSeconds(2));
        assertTrue(holder.waitFor(10, TimeUnit.SECONDS));
        // SIGTERM ran the holder's shutdown hook, which closed H2 (a forced kill would print nothing).
        assertTrue(Files.exists(dir.resolve("local.closed")), "holder shutdown hook did not run");
        assertEquals(1, rows(db));
    }

    @Test void neverTouchesAHolderThatIsNotAnOrphanedBackend() throws Exception {
        Path db = createDatabase();
        Process holder = hold(db, -1);
        // 1) no record at all: unknown process
        var failure = assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofMillis(400)));
        assertTrue(failure.getMessage().contains("in use by another process"), failure.getMessage());
        // 2) our backend, but its desktop shell (here: this JVM) is alive: another running window
        record(db, holder, ProcessHandle.current().pid());
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofMillis(400)));
        // 3) a backend started without a desktop shell (developer run): no shell recorded
        record(db, holder, -1);
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofMillis(400)));
        // 4) recycled pid: the start time does not match the record
        Files.writeString(DesktopDatabaseLockGuard.recordFile(db),
                new DesktopDatabaseLockGuard.Owner(holder.pid(), deadPid(), Instant.EPOCH).encode());
        assertThrows(IllegalStateException.class,
                () -> DesktopDatabaseLockGuard.acquire(db, DesktopDatabaseLockGuard.Owner.self(), Duration.ofMillis(400)));
        assertTrue(holder.isAlive());
        assertTrue(DesktopDatabaseLockGuard.heldElsewhere(db));
    }

    @Test void aHolderThatNeverGetsReadyIsReportedWithWhatItPrinted() throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        Process ended = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "no.such.HolderMain")
                .redirectErrorStream(true).start();
        holders.add(ended);
        var failure = assertThrows(AssertionError.class, () -> awaitReady(ended, Duration.ofSeconds(60)));
        assertTrue(failure.getMessage().contains("exit code 1") && failure.getMessage().contains("no.such.HolderMain"), failure.getMessage());

        Process silent = hold(createDatabase(), -1); // says "ready" once, then nothing more
        failure = assertThrows(AssertionError.class, () -> awaitReady(silent, Duration.ofMillis(300)));
        assertTrue(failure.getMessage().contains("not ready after"), failure.getMessage());
    }

    @Test void onlyAbsoluteH2FileUrlsAreGuarded() {
        assertEquals(Path.of("/a/b/local.mv.db"), DesktopDatabaseLockGuard.mvFile("jdbc:h2:file:/a/b/local" + OPTIONS));
        assertNull(DesktopDatabaseLockGuard.mvFile("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1"));
        assertNull(DesktopDatabaseLockGuard.mvFile("jdbc:h2:file:./relative"));
        assertNull(DesktopDatabaseLockGuard.mvFile(null));
        assertEquals(Path.of("/a/b/local.backend"), DesktopDatabaseLockGuard.recordFile(Path.of("/a/b/local.mv.db")));
    }

    private Path createDatabase() throws Exception {
        try (Connection c = DriverManager.getConnection(url(dir.resolve("local").toString()), "sa", "")) {
            c.createStatement().execute("create table t(i int)");
        }
        return dir.resolve("local.mv.db");
    }

    private Process hold(Path db, long releaseAfterMs) throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                H2HolderMain.class.getName(), url(db.toString().replaceFirst("\\.mv\\.db$", "")), String.valueOf(releaseAfterMs))
                .redirectErrorStream(true).start();
        holders.add(process);
        awaitReady(process, Duration.ofSeconds(60));
        return process;
    }

    /** Reads up to the line "ready": with JAVA_TOOL_OPTIONS set, the JVM prints a line of its own first. */
    static void awaitReady(Process process, Duration limit) throws Exception {
        var printed = new StringBuffer();
        var ready = CompletableFuture.supplyAsync(() -> {
            var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            try {
                for (String line; (line = reader.readLine()) != null; printed.append(line).append('\n'))
                    if (line.equals("ready")) return true;
            } catch (IOException e) {
                printed.append(e).append('\n');
            }
            return false;
        });
        boolean started;
        try {
            started = ready.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("holder not ready after " + limit.toSeconds() + " s; it printed:\n" + printed);
        }
        if (!started) {
            boolean exited = process.waitFor(10, TimeUnit.SECONDS);
            fail("holder ended before it was ready (exit code " + (exited ? process.exitValue() : "unknown") + "); it printed:\n" + printed);
        }
    }

    private static void record(Path db, Process holder, long parentPid) throws Exception {
        Instant started = holder.toHandle().info().startInstant().orElseThrow();
        Files.writeString(DesktopDatabaseLockGuard.recordFile(db),
                new DesktopDatabaseLockGuard.Owner(holder.pid(), parentPid, started).encode());
    }

    private static long deadPid() throws Exception {
        Process gone = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-version")
                .redirectErrorStream(true).start();
        gone.getInputStream().readAllBytes();
        gone.waitFor(10, TimeUnit.SECONDS);
        return gone.pid();
    }

    private int rows(Path db) throws Exception {
        try (Connection c = DriverManager.getConnection(url(db.toString().replaceFirst("\\.mv\\.db$", "")), "sa", "");
             ResultSet r = c.createStatement().executeQuery("select count(*) from t")) {
            r.next();
            return r.getInt(1);
        }
    }

    static String url(String base) { return "jdbc:h2:file:" + base + OPTIONS; }
}
