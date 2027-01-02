// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import com.checkba.localcore.DesktopDatabaseBackup.Limits;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultBootstrapContext;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3130: copies of the closed desktop H2 file, taken before it is opened. */
class DesktopDatabaseBackupTest {
    private static final LocalDateTime DAY = LocalDateTime.of(2026, 12, 31, 9, 0);

    /** No room to spare and no time at all. */
    private static final Limits FULL = new Limits(Long.MAX_VALUE / 2, Duration.ZERO, false);

    @TempDir Path dir;
    private final List<Process> holders = new ArrayList<>();

    @AfterEach void stopHolders() { holders.forEach(Process::destroyForcibly); }

    @Test void aKilledBackendLeavesTheMarkOfAnUncleanCloseAndANormalCloseDoesNot() throws Exception {
        Path db = createDatabase();
        assertTrue(DesktopDatabaseBackup.closedNormally(db));
        kill(db);
        assertFalse(DesktopDatabaseBackup.closedNormally(db));
    }

    @Test void theFirstNormalStartOfADayKeepsOneCopyAndLaterStartsNone() throws Exception {
        Path db = createDatabase();
        start(db, DAY);
        start(db, DAY.plusHours(3));
        assertEquals(List.of("local-20261231-090000-daily.mv.db"), copies());
        start(db, DAY.plusDays(1));
        assertEquals(2, copies().size());
    }

    @Test void afterAnUncleanCloseTheFileIsCopiedByteForByteBeforeItIsOpened() throws Exception {
        Path db = createDatabase();
        start(db, DAY);
        kill(db);
        byte[] before = Files.readAllBytes(db);
        start(db, DAY.plusHours(1));
        assertEquals(List.of("local-20261231-090000-daily.mv.db", "local-20261231-100000-unclean.mv.db"), copies());
        Path copy = backups().resolve("local-20261231-100000-unclean.mv.db");
        assertArrayEquals(before, Files.readAllBytes(copy));
        assertArrayEquals(before, Files.readAllBytes(db), "the original must not change");
        assertEquals(1, rows(copy));
    }

    /** Left by a kill while chunks were moved and a normal close soon after: a chunk that is gone, listed where another one is. */
    @Test void aNormallyClosedFileThatListsTwoChunksAtTheSamePositionIsCopiedAndOpens() throws Exception {
        Path db = createDatabase();
        start(db, DAY);
        byte[] before = listAChunkThatIsGone(db);
        start(db, DAY.plusHours(1));
        assertEquals(List.of("local-20261231-090000-daily.mv.db", "local-20261231-100000-unclean.mv.db"), copies());
        assertArrayEquals(before, Files.readAllBytes(backups().resolve("local-20261231-100000-unclean.mv.db")));
        assertArrayEquals(before, Files.readAllBytes(db), "the original must not change");
        assertEquals(1, rows(db));
    }

    @Test void lookingAtADatabaseDoesNotChangeIt() throws Exception {
        Path db = createDatabase();
        for (boolean normally : new boolean[] {true, false}) {
            if (normally) closeNormally(db); else kill(db);
            byte[] before = Files.readAllBytes(db);
            var modified = Files.getLastModifiedTime(db);
            DesktopDatabaseBackup.beforeOpen(db, DAY, FULL);
            assertEquals(List.of(), copies());
            assertArrayEquals(before, Files.readAllBytes(db));
            assertEquals(modified, Files.getLastModifiedTime(db));
            assertFalse(Files.exists(DesktopDatabaseBackup.noteFile(db)), "a complete database is opened without a copy");
        }
    }

    @Test void aDatabaseToBeCorrectedStaysClosedWhileItCannotBeCopied() throws Exception {
        Path db = createDatabase();
        byte[] before = listAChunkThatIsGone(db);
        // Whatever goes wrong while copying: here the name is taken.
        Files.createDirectories(backups().resolve("local-20261231-090000-unclean.mv.db"));
        for (int i = 0; i < 2; i++) assertStaysClosed(db, before, "copy");
        Files.delete(backups().resolve("local-20261231-090000-unclean.mv.db"));
        start(db, DAY);
        assertArrayEquals(before, Files.readAllBytes(backups().resolve(copies().get(0))));
        assertEquals(1, rows(db));
    }

    /** Trying again would never help there, the user has to move the folder away. */
    @Test void aBackupFolderThatCannotBeUsedIsNamedAsTheReason() throws Exception {
        Path db = createDatabase();
        byte[] before = listAChunkThatIsGone(db);
        Files.writeString(backups(), "a file, not a folder");
        assertStaysClosed(db, before, "folder");
        Files.delete(backups());
        if (link(backups(), Files.createDirectory(dir.resolve("elsewhere")))) {
            assertStaysClosed(db, before, "folder");
            Files.delete(backups());
        }
        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            Files.createDirectory(backups());
            try {
                for (String permissions : List.of("r-x------", "---------")) {
                    Files.setPosixFilePermissions(backups(), PosixFilePermissions.fromString(permissions));
                    if (!Files.isWritable(backups())) assertStaysClosed(db, before, "folder"); // root can write anyway
                }
            } finally {
                Files.setPosixFilePermissions(backups(), PosixFilePermissions.fromString("rwx------"));
            }
            Files.delete(backups());
        }
        start(db, DAY);
        assertArrayEquals(before, Files.readAllBytes(backups().resolve(copies().get(0))));
        assertEquals(1, rows(db));
    }

    private void assertStaysClosed(Path db, byte[] before, String why) throws Exception {
        Files.deleteIfExists(DesktopDatabaseBackup.noteFile(db));
        var stopped = assertThrows(IllegalStateException.class, () -> DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT));
        assertFalse(DesktopDatabaseBackup.unreadable(stopped), "must not replace the note");
        var note = new ObjectMapper().readTree(DesktopDatabaseBackup.noteFile(db).toFile());
        assertEquals(why, note.path("stopped").asText());
        assertEquals(db.toString(), note.path("file").asText());
        assertEquals(backups().toString(), note.path("backupDir").asText());
        assertArrayEquals(before, Files.readAllBytes(db));
    }

    /** The process was killed and the newest version is damaged: opening the file would go back to an older one. */
    @Test void aDatabaseThatWouldGoBackToAnOlderVersionIsToBeCorrected() throws Exception {
        Path db = dir.resolve("local.mv.db");
        try (MVStore store = new MVStore.Builder().fileName(db.toString()).autoCommitDisabled().open()) {
            for (int i = 0; i < 5; i++) { store.openMap("m").put(i, "x".repeat(9000)); store.commit(); }
            store.close(0);
        }
        byte[] file = Files.readAllBytes(db);
        long newest = 0;
        for (int at : new int[] {0, 4096}) {
            String header = new String(file, at, 4096, StandardCharsets.ISO_8859_1);
            newest = Long.parseLong(header.replaceFirst("(?s).*?block:([0-9a-f]+).*", "$1"), 16);
            String killed = header.substring(0, header.indexOf(",fletcher:")).replace(",clean:1", "");
            byte[] bytes = killed.getBytes(StandardCharsets.ISO_8859_1);
            killed += ",fletcher:" + Integer.toHexString(org.h2.mvstore.DataUtils.getFletcher32(bytes, 0, bytes.length)) + "\n";
            java.util.Arrays.fill(file, at, at + 4096, (byte) 0);
            System.arraycopy(killed.getBytes(StandardCharsets.ISO_8859_1), 0, file, at, killed.length());
        }
        Files.write(db, file);
        assertFalse(DesktopDatabaseBackup.closedNormally(db));
        DesktopDatabaseBackup.beforeOpen(db, DAY, FULL);
        assertFalse(Files.exists(DesktopDatabaseBackup.noteFile(db)), "killed, but complete");

        java.util.Arrays.fill(file, (int) newest * 4096, (int) newest * 4096 + 64, (byte) 0);
        Files.write(db, file);
        Files.createDirectories(backups().resolve("local-20261231-090000-unclean.mv.db"));
        assertStaysClosed(db, file, "copy");
        byte[] headersOnly = java.util.Arrays.copyOf(file, 9000);
        Files.write(db, headersOnly);
        for (int i = 0; i < 2; i++) assertStaysClosed(db, headersOnly, "copy"); // and the look lets go of the file
    }

    @Test void whyTheDatabaseStayedClosedIsSaidOnTheOutputWhenTheNoteCannotBeWritten() throws Exception {
        Path db = createDatabase();
        byte[] before = listAChunkThatIsGone(db);
        Files.writeString(backups(), "a file, not a folder");
        Files.createDirectory(DesktopDatabaseBackup.noteFile(db));
        var output = new ByteArrayOutputStream();
        PrintStream console = System.out;
        System.setOut(new PrintStream(output, true, StandardCharsets.US_ASCII));
        try {
            assertThrows(IllegalStateException.class, () -> DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT));
        } finally {
            System.setOut(console);
        }
        String line = output.toString(StandardCharsets.US_ASCII).lines().filter(l -> l.startsWith("AWD_DATABASE_NOTE ")).findFirst().orElseThrow();
        var note = new ObjectMapper().readTree(line.substring("AWD_DATABASE_NOTE ".length()));
        assertEquals("folder", note.path("stopped").asText());
        assertEquals(db.toString(), note.path("file").asText());
        assertArrayEquals(before, Files.readAllBytes(db));
    }

    /** One copy of the state before the correction is enough, also when that start never became ready. */
    @Test void aCopyKeptByAnEarlierStartCountsOnlyWhileItIsThere() throws Exception {
        Path db = createDatabase();
        listAChunkThatIsGone(db);
        DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT); // never ready
        DesktopDatabaseBackup.beforeOpen(db, DAY.plusHours(1), FULL);
        assertEquals(List.of("local-20261231-090000-unclean.mv.db"), copies());
        Files.delete(backups().resolve(copies().get(0)));
        DesktopDatabaseBackup.beforeOpen(db, DAY.plusHours(2), FULL);
        assertEquals(List.of("local-20261231-110000-unclean.mv.db"), copies());
    }

    /** The start that left the mark failed, then an older version of the app, which does not know it, was used. */
    @Test void aCopyOfAnotherStateDoesNotCountForADatabaseToBeCorrected() throws Exception {
        Path db = createDatabase();
        kill(db);
        DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT); // never ready
        byte[] now = listAChunkThatIsGone(db);
        for (int hour = 1; hour < 3; hour++) DesktopDatabaseBackup.beforeOpen(db, DAY.plusHours(hour), Limits.DEFAULT);
        assertEquals(List.of("local-20261231-090000-unclean.mv.db", "local-20261231-100000-unclean.mv.db"), copies());
        assertArrayEquals(now, Files.readAllBytes(backups().resolve(copies().get(1))));
    }

    /** Neither a file that was cut short nor one that is no database can be judged. */
    @Test void aDatabaseThatCannotBeJudgedIsNotOpenedWithoutACopyEither() throws Exception {
        Path db = createDatabase();
        byte[] whole = Files.readAllBytes(db);
        Files.writeString(backups(), "a file, not a folder");
        for (byte[] broken : List.of(java.util.Arrays.copyOf(whole, 9000), new byte[20000])) {
            Files.write(db, broken);
            assertThrows(IllegalStateException.class, () -> DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT));
            assertArrayEquals(broken, Files.readAllBytes(db));
        }
        Files.write(db, new byte[0]);
        assertDoesNotThrow(() -> DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT), "an empty file holds nothing");
    }

    /** The limits are for complete databases: this one is copied with less room left, and for as long as it takes. */
    @Test void theCopyOfADatabaseToBeCorrectedIsFinished() throws Exception {
        Path db = createDatabase();
        byte[] before = listAChunkThatIsGone(db);
        // The start before this one was killed while it copied: half a copy counts as none.
        Files.createDirectories(backups());
        Files.writeString(backups().resolve(".start-pending"), "");
        Files.write(backups().resolve("local-20261231-080000-unclean.mv.db.tmp"), java.util.Arrays.copyOf(before, before.length / 2));
        start(db, DAY, FULL);
        assertEquals(List.of("local-20261231-090000-unclean.mv.db"), copies());
        assertArrayEquals(before, Files.readAllBytes(backups().resolve(copies().get(0))));
        assertFalse(Files.exists(DesktopDatabaseBackup.copyingFile(db)));
    }

    /** The shell does not count this time. It must still notice a start that hangs, and nothing is said about later reads. */
    @Test void whileH2ReadsThroughTheFileThatIsSaidAsLongAsItGetsOn() throws Exception {
        Path db = createDatabase();
        listAChunkThatIsGone(db);
        Path note = DesktopDatabaseBackup.readingFile(db);
        var hang = new java.util.concurrent.CountDownLatch(1);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var hangs = new java.util.concurrent.atomic.AtomicBoolean();
        SlowFile.beforeRead = () -> {
            try {
                Thread.sleep(40);
                if (reads.incrementAndGet() >= 5 && Files.exists(note) && hangs.compareAndSet(false, true)) hang.await();
            } catch (InterruptedException e) { throw new IllegalStateException(e); }
        };
        org.h2.store.fs.FilePath.register(new SlowFile());
        Thread teller = DesktopDatabaseBackup.tellReading(db, 50);
        var opened = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                new MVStore.Builder().fileName("slow:" + db).readOnly().open());
        try {
            await(hangs::get, "said while it reads");
            Thread.sleep(150);
            String said = Files.readString(note);
            Thread.sleep(300);
            assertEquals(said, Files.readString(note), "not said again while nothing is read");
            hang.countDown();
            await(() -> { try { return !Files.readString(note).equals(said); } catch (java.io.IOException e) { return false; } }, "it gets on again");
            try (MVStore store = opened.get(60, TimeUnit.SECONDS)) {
                Thread.sleep(150);
                Files.delete(note);
                long before = store.getFileStore().getReadCount();
                for (int i = 0; i < 10; i++) store.getFileStore().readFully(null, 0, 4096);
                assertTrue(store.getFileStore().getReadCount() > before);
                Thread.sleep(150);
                assertFalse(Files.exists(note), "it is open, reading is ordinary work now");
            }
            Files.writeString(note, "{}");
        } finally {
            hang.countDown();
            teller.interrupt();
            teller.join(10_000);
            org.h2.store.fs.FilePath.unregister(new SlowFile());
        }
        assertFalse(Files.exists(note), "the start is over");
    }

    private static void await(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); !done.getAsBoolean(); Thread.sleep(10)) assertTrue(System.nanoTime() < end, what);
    }

    /** "slow:/path": the file at /path, with something to wait for before each read. */
    public static final class SlowFile extends org.h2.store.fs.FilePathWrapper {
        static volatile Runnable beforeRead = () -> { };

        @Override public String getScheme() { return "slow"; }

        @Override public FileChannel open(String mode) throws java.io.IOException {
            FileChannel file = super.open(mode);
            return new org.h2.store.fs.FileBase() {
                @Override public int read(ByteBuffer to, long at) throws java.io.IOException { beforeRead.run(); return file.read(to, at); }
                @Override public int read(ByteBuffer to) throws java.io.IOException { beforeRead.run(); return file.read(to); }
                @Override public int write(ByteBuffer from) throws java.io.IOException { return file.write(from); }
                @Override public long size() throws java.io.IOException { return file.size(); }
                @Override public long position() throws java.io.IOException { return file.position(); }
                @Override public FileChannel position(long at) throws java.io.IOException { file.position(at); return this; }
                @Override public FileChannel truncate(long size) throws java.io.IOException { file.truncate(size); return this; }
                @Override public java.nio.channels.FileLock tryLock(long at, long size, boolean shared) throws java.io.IOException { return file.tryLock(at, size, shared); }
                @Override protected void implCloseChannel() throws java.io.IOException { file.close(); }
            };
        }
    }

    @Test void onlyTheLastCopiesOfEachKindStayAndOtherFilesAreLeftAlone() throws Exception {
        Path db = createDatabase();
        Files.createDirectories(backups());
        Files.writeString(backups().resolve("mine.mv.db"), "x");
        Files.writeString(backups().resolve("local-20260101-090000-daily.mv.db.bak"), "x");
        for (int day = 0; day < 5; day++) start(db, DAY.plusDays(day));
        for (int hour = 1; hour < 4; hour++) { kill(db); start(db, DAY.plusDays(4).plusHours(hour)); }
        assertEquals(List.of("local-20260101-090000-daily.mv.db.bak",
                "local-20270102-090000-daily.mv.db", "local-20270103-090000-daily.mv.db", "local-20270104-090000-daily.mv.db",
                "local-20270104-110000-unclean.mv.db", "local-20270104-120000-unclean.mv.db", "mine.mv.db"), copies());
    }

    /** Otherwise a database that never opens would push the good copies out, one restart at a time. */
    @Test void startsThatNeverGetReadyDoNotPushOutTheGoodCopies() throws Exception {
        Path db = createDatabase();
        start(db, DAY);
        for (int day = 1; day < 6; day++) {
            kill(db);
            DesktopDatabaseBackup.beforeOpen(db, DAY.plusDays(day), Limits.DEFAULT); // never ready
        }
        assertEquals(List.of("local-20261231-090000-daily.mv.db", "local-20270101-090000-unclean.mv.db"), copies());
        closeNormally(db);
        DesktopDatabaseBackup.beforeOpen(db, DAY.plusDays(7), Limits.DEFAULT); // closed well, but still never ready
        assertEquals(2, copies().size());
        DesktopDatabaseBackup.ready(db);
        start(db, DAY.plusDays(8));
        assertEquals(3, copies().size());
    }

    @Test void aNearlyFullDiskOrASlowDiskMeansNoCopyAndNoFailure() throws Exception {
        Path db = createDatabase();
        DesktopDatabaseBackup.beforeOpen(db, DAY, new Limits(Long.MAX_VALUE / 2, Duration.ofSeconds(30), true));
        assertEquals(List.of(), copies());
        DesktopDatabaseBackup.ready(db);
        DesktopDatabaseBackup.beforeOpen(db, DAY, new Limits(0, Duration.ZERO, false));
        assertEquals(List.of(), copies(), "a copy that ran out of time leaves nothing behind");
        DesktopDatabaseBackup.ready(db);
        DesktopDatabaseBackup.beforeOpen(db, DAY, new Limits(0, Duration.ofSeconds(30), false));
        assertEquals(1, copies().size());
        assertArrayEquals(Files.readAllBytes(db), Files.readAllBytes(backups().resolve(copies().get(0))));
    }

    @Test void aHalfCopyOfAnEarlierStartIsClearedAndAnUnusableFolderDoesNotStopTheStart() throws Exception {
        Path db = createDatabase();
        Files.createDirectories(backups());
        Files.writeString(backups().resolve("local-20261230-090000-daily.mv.db.tmp"), "half");
        start(db, DAY);
        assertEquals(List.of("local-20261231-090000-daily.mv.db"), copies());

        Path other = Files.createDirectory(dir.resolve("other")).resolve("local.mv.db");
        Files.copy(db, other);
        Files.writeString(other.resolveSibling(DesktopDatabaseBackup.FOLDER), "a file, not a folder");
        assertDoesNotThrow(() -> DesktopDatabaseBackup.beforeOpen(other, DAY, Limits.DEFAULT));
    }

    @Test void aDatabaseAnotherProcessHoldsIsNeverCopied() throws Exception {
        Path db = createDatabase();
        hold(db);
        // It cannot be looked at either, which does not make it one to be corrected: H2 says that it is in use.
        DesktopDatabaseBackup.beforeOpen(db, DAY, Limits.DEFAULT);
        assertEquals(List.of(), copies());
        assertFalse(Files.exists(DesktopDatabaseBackup.noteFile(db)));
    }

    @Test void onlyTheOwnerCanReadTheCopies() throws Exception {
        if (!Files.getFileStore(dir).supportsFileAttributeView("posix")) return;
        Path db = createDatabase();
        Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-r--r--"));
        for (boolean fastCopy : new boolean[] {true, false}) {
            DesktopDatabaseBackup.beforeOpen(db, fastCopy ? DAY : DAY.plusDays(1), new Limits(0, Duration.ofSeconds(30), fastCopy));
            DesktopDatabaseBackup.ready(db);
        }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(backups())));
        assertEquals(2, copies().size());
        for (String copy : copies())
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(backups().resolve(copy))), copy);
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(db)));
    }

    /** A linked folder leads somewhere else: nothing may be written or deleted there. */
    @Test void aLinkedFolderIsNeitherWrittenNorCleared() throws Exception {
        Path db = createDatabase();
        Path outside = Files.createDirectory(dir.resolve("outside"));
        List<String> theirs = List.of(".start-pending", "local-20260101-090000-daily.mv.db", "local-20260102-090000-daily.mv.db",
                "local-20260103-090000-daily.mv.db", "local-20260104-090000-daily.mv.db", "local-20260105-090000-daily.mv.db.tmp");
        for (String name : theirs) Files.writeString(outside.resolve(name), "theirs");
        if (!link(backups(), outside)) return;
        start(db, DAY);
        kill(db);
        start(db, DAY.plusDays(1));
        try (var files = Files.list(outside)) {
            assertEquals(theirs, files.map(f -> f.getFileName().toString()).sorted().toList());
        }
        for (String name : theirs) assertEquals("theirs", Files.readString(outside.resolve(name)));
        DesktopDatabaseBackup.noteUnreadable(db);
        assertTrue(new ObjectMapper().readTree(DesktopDatabaseBackup.noteFile(db).toFile()).path("latestBackup").isNull());
    }

    @Test void linkedFilesInTheFolderAreNeitherFollowedNorDeleted() throws Exception {
        Path db = createDatabase();
        Path outside = Files.writeString(dir.resolve("outside"), "theirs");
        Files.createDirectories(backups());
        List<String> links = List.of("local-20260101-090000-daily.mv.db", "local-20260102-090000-daily.mv.db.tmp", "local-20261231-090000-daily.mv.db");
        for (String name : links) if (!link(backups().resolve(name), outside)) return;
        for (int day = 0; day < 5; day++) start(db, DAY.plusDays(day));
        for (String name : links) assertTrue(Files.isSymbolicLink(backups().resolve(name)), name);
        assertEquals(3, copies().size() - links.size(), "the links do not count as copies");

        Path mark = backups().resolve(".start-pending");
        assertTrue(link(mark, outside));
        start(db, DAY.plusDays(9));
        assertTrue(Files.isSymbolicLink(mark));
        assertEquals("theirs", Files.readString(outside));
    }

    /** The copy may take half a minute; what was checked before it is checked again after it. */
    @Test void aMarkThatBecomesALinkDuringTheCopyIsNotFollowed() throws Exception {
        Path outside = Files.writeString(dir.resolve("outside"), "theirs");
        if (!link(dir.resolve("probe"), outside)) return;
        boolean inTime = false;
        for (int attempt = 0; attempt < 10 && !inTime; attempt++) {
            Path db = Files.createDirectory(dir.resolve("big" + attempt)).resolve("local.mv.db");
            try (var file = new RandomAccessFile(db.toFile(), "rw")) { file.setLength(128L << 20); }
            Path half = DesktopDatabaseBackup.folder(db).resolve("local-20261231-090000-unclean.mv.db.tmp");
            Path mark = half.resolveSibling(".start-pending");
            var swap = CompletableFuture.supplyAsync(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!Files.exists(half) && System.nanoTime() < deadline) Thread.onSpinWait();
                try {
                    Files.delete(mark);
                    return link(mark, outside) && Files.exists(half);
                } catch (Exception e) { throw new IllegalStateException(e); }
            });
            DesktopDatabaseBackup.beforeOpen(db, DAY, new Limits(0, Duration.ofSeconds(30), false));
            inTime = swap.get(30, TimeUnit.SECONDS);
            assertEquals("theirs", Files.readString(outside));
            assertTrue(Files.isSymbolicLink(mark));
            Files.delete(db);
        }
        assertTrue(inTime, "the mark was never swapped while the copy was running");
    }

    @Test void aLinkWithTheNameOfTheHalfCopyIsNeitherFollowedNorDeleted() throws Exception {
        Path db = createDatabase();
        Path outside = Files.writeString(dir.resolve("outside"), "theirs");
        Path half = Files.createDirectories(backups()).resolve("local-20261231-090000-daily.mv.db.tmp");
        if (!link(half, outside)) return;
        for (boolean fastCopy : new boolean[] {true, false}) {
            DesktopDatabaseBackup.beforeOpen(db, DAY, new Limits(0, Duration.ofSeconds(30), fastCopy));
            DesktopDatabaseBackup.ready(db);
            assertTrue(Files.isSymbolicLink(half));
            assertEquals("theirs", Files.readString(outside));
        }
    }

    @Test void aLinkedDatabaseFileIsCopiedFromWhereItIs() throws Exception {
        Path db = createDatabase();
        byte[] before = listAChunkThatIsGone(db);
        Path linked = Files.createDirectory(dir.resolve("linked")).resolve("local.mv.db");
        if (!link(linked, db)) return;
        for (boolean fastCopy : new boolean[] {true, false}) {
            start(linked, fastCopy ? DAY : DAY.plusHours(1), new Limits(0, Duration.ofSeconds(30), fastCopy));
            Path copy = DesktopDatabaseBackup.folder(linked).resolve("local-20261231-" + (fastCopy ? "09" : "10") + "0000-unclean.mv.db");
            assertFalse(Files.isSymbolicLink(copy));
            assertArrayEquals(before, Files.readAllBytes(copy));
        }
        assertTrue(Files.isSymbolicLink(linked));
        assertEquals(1, rows(linked));
    }

    /** False where the account may not make links (Windows without developer mode). */
    private static boolean link(Path link, Path target) throws Exception {
        try { Files.createSymbolicLink(link, target); return true; }
        catch (java.nio.file.FileSystemException e) {
            if (System.getProperty("os.name").startsWith("Windows")) return false;
            throw e;
        }
    }

    @Test void aDatabaseThatCannotBeReadIsToldApartFromOneInUseAndFromOtherFailures() {
        var missingRow = new SQLException("Row \"1\" not found in primary index", "90143", 90143);
        assertTrue(DesktopDatabaseBackup.unreadable(new RuntimeException("bean", new RuntimeException(new SQLException("timeout", "HYT00", 50200, missingRow)))));
        assertTrue(DesktopDatabaseBackup.unreadable(new IllegalStateException(new MVStoreException(6, "File corrupted"))));
        assertFalse(DesktopDatabaseBackup.unreadable(new SQLException("in use", "90020", 90020, new MVStoreException(7, "The file is locked"))));
        assertFalse(DesktopDatabaseBackup.unreadable(new SQLException("timeout", "HYT00", 50200)));
        assertFalse(DesktopDatabaseBackup.unreadable(new IllegalStateException("port in use")));
        var loop = new RuntimeException("a"); loop.initCause(new RuntimeException("b", loop));
        assertFalse(DesktopDatabaseBackup.unreadable(loop));
    }

    @Test void theFailureNoteNamesTheDatabaseAndTheNewestCopyAndTheDatabaseStays() throws Exception {
        Path db = createDatabase();
        start(db, DAY);
        byte[] before = Files.readAllBytes(db);
        DesktopDatabaseBackup.noteUnreadable(db);
        var note = new ObjectMapper().readTree(DesktopDatabaseBackup.noteFile(db).toFile());
        assertEquals(db.toString(), note.path("file").asText());
        assertEquals(backups().toString(), note.path("backupDir").asText());
        assertEquals("local-20261231-090000-daily.mv.db", note.path("latestBackup").asText());
        assertArrayEquals(before, Files.readAllBytes(db));

        Path bare = Files.createDirectory(dir.resolve("bare")).resolve("local.mv.db");
        Files.copy(db, bare);
        DesktopDatabaseBackup.noteUnreadable(bare);
        assertTrue(new ObjectMapper().readTree(DesktopDatabaseBackup.noteFile(bare).toFile()).path("latestBackup").isNull());
    }

    /** The wiring: the copy is taken by the lock guard's own event, the marks by the start's outcome. */
    @Test void aStartOfTheDesktopBackendTakesTheCopyAndAFailedOneLeavesTheNote() throws Exception {
        Path db = createDatabase();
        var env = new StandardEnvironment();
        env.setActiveProfiles("desktop");
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("security.local-mode", "true",
                "spring.datasource.url", DesktopDatabaseLockGuardTest.url(dir.resolve("local").toString()))));
        var app = new SpringApplication();
        var prepared = new ApplicationEnvironmentPreparedEvent(new DefaultBootstrapContext(), app, new String[0], env);
        for (Path old : List.of(DesktopDatabaseBackup.noteFile(db), DesktopDatabaseBackup.readingFile(db))) Files.writeString(old, "an earlier start");
        var backup = new DesktopDatabaseBackup();
        var guard = new DesktopDatabaseLockGuard();
        assertTrue(backup.getOrder() < guard.getOrder());
        backup.onApplicationEvent(prepared);
        assertFalse(Files.exists(DesktopDatabaseBackup.noteFile(db)), "the note of an earlier start is gone");
        assertFalse(Files.exists(DesktopDatabaseBackup.readingFile(db)));
        Thread teller = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("database-reading") && t.isAlive()).findFirst().orElseThrow();
        guard.onApplicationEvent(prepared);
        assertEquals(1, copies().size());

        backup.onApplicationEvent(new ApplicationFailedEvent(app, new String[0], null, new IllegalStateException("port in use")));
        assertFalse(Files.exists(DesktopDatabaseBackup.noteFile(db)));
        teller.join(10_000);
        assertFalse(teller.isAlive(), "until the start is over");
        backup.onApplicationEvent(new ApplicationFailedEvent(app, new String[0], null, new SQLException("row", "90143", 90143)));
        assertTrue(Files.exists(DesktopDatabaseBackup.noteFile(db)));
    }

    private void start(Path db, LocalDateTime at) {
        DesktopDatabaseBackup.beforeOpen(db, at, Limits.DEFAULT);
        DesktopDatabaseBackup.ready(db);
    }

    private void start(Path db, LocalDateTime at, Limits limits) {
        DesktopDatabaseBackup.beforeOpen(db, at, limits);
        DesktopDatabaseBackup.ready(db);
    }

    /** As if it was closed normally, with a chunk in its list that is gone and another one in its place. */
    private byte[] listAChunkThatIsGone(Path db) throws Exception {
        closeNormally(db);
        try (Connection c = open(db)) { c.createStatement().execute("delete from t"); c.createStatement().execute("insert into t values (1)"); }
        try (MVStore store = new MVStore.Builder().fileName(db.toString()).autoCommitDisabled().open()) {
            var field = org.h2.mvstore.FileStore.class.getDeclaredField("layout");
            field.setAccessible(true);
            @SuppressWarnings("unchecked") var layout = (org.h2.mvstore.MVMap<String, String>) field.get(store.getFileStore());
            String chunk = layout.get(layout.ceilingKey("chunk."));
            layout.put("chunk.3ff", chunk.replaceFirst("chunk:[0-9a-f]+", "chunk:3ff").replaceFirst(",livePages:[0-9a-f]+", "") + ",livePages:0");
            store.openMap("other").put("k", "v");
            store.commit();
            store.close(0);
        }
        assertTrue(DesktopDatabaseBackup.closedNormally(db));
        return Files.readAllBytes(db);
    }

    private Path backups() { return dir.resolve(DesktopDatabaseBackup.FOLDER); }

    private List<String> copies() throws Exception {
        if (!Files.exists(backups())) return List.of();
        try (var files = Files.list(backups())) {
            return files.map(f -> f.getFileName().toString()).filter(n -> !n.startsWith(".")).sorted().toList();
        }
    }

    private Path createDatabase() throws Exception {
        try (Connection c = open(dir.resolve("local.mv.db"))) { c.createStatement().execute("create table t(i int)"); }
        return dir.resolve("local.mv.db");
    }

    private void closeNormally(Path db) throws Exception {
        try (Connection c = open(db)) { c.createStatement().execute("insert into t values (2)"); }
        assertTrue(DesktopDatabaseBackup.closedNormally(db));
    }

    private int rows(Path db) throws Exception {
        try (Connection c = open(db); var r = c.createStatement().executeQuery("select count(*) from t")) { r.next(); return r.getInt(1); }
    }

    private static Connection open(Path db) throws SQLException {
        return DriverManager.getConnection(DesktopDatabaseLockGuardTest.url(db.toString().replaceFirst("\\.mv\\.db$", "")), "sa", "");
    }

    private Process hold(Path db) throws Exception {
        Process process = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-cp",
                System.getProperty("java.class.path"), H2HolderMain.class.getName(),
                DesktopDatabaseLockGuardTest.url(db.toString().replaceFirst("\\.mv\\.db$", "")), "-1")
                .redirectErrorStream(true).start();
        holders.add(process);
        DesktopDatabaseLockGuardTest.awaitReady(process, Duration.ofSeconds(60));
        return process;
    }

    /** A real second JVM writes, its write reaches the file, then it is killed. */
    private void kill(Path db) throws Exception {
        Process process = hold(db);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (DesktopDatabaseBackup.closedNormally(db) && System.nanoTime() < deadline) Thread.sleep(50);
        Thread.sleep(300);
        process.destroyForcibly();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
    }
}
