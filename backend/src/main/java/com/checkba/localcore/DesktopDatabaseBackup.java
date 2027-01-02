// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.h2.mvstore.RandomAccessStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.event.SpringApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Copies of the desktop H2 file (dev-board#3130). {@link DesktopDatabaseLockGuard} calls {@link #beforeOpen} once
 * no process holds the file and before H2 opens it, so a copy is always of a closed database. One is taken when the
 * last run did not close the database (a killed backend can leave tables and indexes from different moments) or H2
 * has to correct something in the file, and one on the first normal start of a day.
 *
 * <p>Without a copy a complete database is opened all the same. One that H2 would correct, or that cannot be judged, is
 * not: the start ends before anything is written, and a note next to the file tells the desktop shell why. Such a copy
 * may take as long as it needs; the shell waits while {@link #copyingFile} keeps changing. So it does while H2 reads
 * through the whole file, when it is looked at here and when it is opened ({@link #readingFile}).
 *
 * <p>A linked database file is copied from where it is. Links in the backup folder, or in its place, are not followed:
 * nothing is written or deleted there. Nothing here repairs, replaces or restores the database.
 */
public final class DesktopDatabaseBackup implements ApplicationListener<SpringApplicationEvent>, Ordered {
    private static final Logger log = LoggerFactory.getLogger(DesktopDatabaseBackup.class);
    static final String FOLDER = "database-backups";
    /** Exists from {@link #beforeOpen} until the application is ready; names the unclean copy it took, and of what. */
    private static final String PENDING = ".start-pending";
    private static final String DAILY = "daily", UNCLEAN = "unclean";
    private static final int KEEP_DAILY = 3, KEEP_UNCLEAN = 2;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** H2 writes its file header twice, one 4096-byte block each. */
    private static final int HEADER_BLOCK = 4096;
    /** Left on the disk next to a copy that has to be made: H2 writes too. */
    private static final long MIN_FREE_TO_REPAIR = 256L << 20;
    /** H2: file corrupted, row missing from an index (read / delete), I/O error, internal error. */
    private static final Set<Integer> UNREADABLE = Set.of(90030, 90143, 90112, 90028, 90031, 50000);
    private static final int IN_USE = 90020;

    /**
     * {@code fastCopy}: APFS clones a file of any size at once (the JDK does it only with COPY_ATTRIBUTES);
     * elsewhere the bytes are copied until {@code maxTime}. Both limits are for a database that is complete.
     */
    record Limits(long minFreeAfter, Duration maxTime, boolean fastCopy) {
        // The shell gives the backend 120 s to start; a normal start takes under 20 s.
        static final Limits DEFAULT = new Limits(2L << 30, Duration.ofSeconds(30), true);
    }

    private Path database;
    private Thread reading;

    /** Before the lock guard, so that a note of an earlier start never survives into this one. */
    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 19; }

    @Override public void onApplicationEvent(SpringApplicationEvent event) {
        if (event instanceof ApplicationEnvironmentPreparedEvent prepared && database == null) {
            var env = prepared.getEnvironment();
            if (!env.acceptsProfiles(Profiles.of("desktop"))
                    || !env.getProperty("security.local-mode", Boolean.class, false)) return;
            database = DesktopDatabaseLockGuard.mvFile(env.getProperty("spring.datasource.url"));
            if (database == null) return;
            for (Path old : List.of(noteFile(database), copyingFile(database), readingFile(database))) delete(old);
            reading = tellReading(database, 1000);
        } else if (event instanceof ApplicationReadyEvent && database != null) {
            reading.interrupt();
            ready(database);
        } else if (event instanceof ApplicationFailedEvent failed && database != null) {
            reading.interrupt();
            if (unreadable(failed.getException())) noteUnreadable(database);
        }
    }

    static void beforeOpen(Path database) { beforeOpen(database, LocalDateTime.now(), Limits.DEFAULT); }

    static void beforeOpen(Path database, LocalDateTime now, Limits limits) {
        Look look = new Look(database);
        try {
            keepCopy(database, now, limits, look);
        } catch (IOException | RuntimeException e) {
            if (look.kept) {
                log.warn("Copied the local database, but could not tidy up: {}", e.toString());
            } else if (!look.repairNeeded()) {
                log.warn("The local database is opened without a copy, it is complete: {}", e.toString());
            } else {
                stop(database, e);
            }
        } finally {
            delete(copyingFile(database));
        }
    }

    private static void keepCopy(Path database, LocalDateTime now, Limits limits, Look look) throws IOException {
        Path folder = folder(database);
        Path pending = folder.resolve(PENDING);
        boolean unclean = !closedNormally(database) || look.repairNeeded();
        for (Path path : List.of(folder, pending)) {
            if (linked(path)) throw new IOException(path + " is a link");
        }
        createPrivate(folder);
        clearHalfCopies(folder, prefix(database));
        // The last start never became ready: the database may be the reason. Keep one copy of that state and
        // no more, or restart after restart would push the good copies out.
        boolean lastStartFailed = Files.exists(pending);
        String state = lastStartFailed ? Files.readString(pending) : "";
        boolean wanted = unclean ? !alreadyCopied(database, state, look) : !lastStartFailed && !hasDailyOf(database, now);
        if (!lastStartFailed) mark(pending, "");
        if (!wanted) return;
        String kind = unclean ? UNCLEAN : DAILY;
        Path target = folder.resolve(prefix(database) + STAMP.format(now) + "-" + kind + ".mv.db");
        copy(database, target, limits, look);
        look.kept = true;
        if (unclean) mark(pending, copied(target) + state(database));
        prune(database, kind, unclean ? KEEP_UNCLEAN : KEEP_DAILY);
    }

    /**
     * The failed start may have written to the database after the copy, which is no reason for another one. But an
     * older version of the app may have been used since, which does not know the mark: a database that has to be
     * corrected needs a copy of exactly what is there now.
     */
    private static boolean alreadyCopied(Path database, String state, Look look) throws IOException {
        if (copies(database, UNCLEAN).stream().noneMatch(file -> state.startsWith(copied(file)))) return false;
        return state.endsWith(state(database)) || !look.repairNeeded();
    }

    private static String copied(Path copy) { return UNCLEAN + " " + copy.getFileName() + " "; }

    private static String state(Path database) throws IOException {
        return Files.size(database) + " " + Files.getLastModifiedTime(database);
    }

    /** Whether H2 would correct something in the file; reads it once, without writing, and only when asked. */
    private static final class Look {
        private final Path database;
        private Boolean repairNeeded;
        private boolean kept;

        private Look(Path database) { this.database = database; }

        private boolean repairNeeded() {
            if (repairNeeded == null) repairNeeded = look();
            return repairNeeded;
        }

        private boolean look() {
            try {
                if (Files.size(database) == 0) return false;
            } catch (IOException e) { /* H2 says more */ }
            try (MVStore store = new MVStore.Builder().fileName(database.toString()).readOnly().open()) {
                if (!((RandomAccessStore) store.getFileStore()).isRepairNeeded()) return false;
                log.warn("The local database has to be corrected when it is opened");
            } catch (MVStoreException e) {
                if (e.getErrorCode() == DataUtils.ERROR_FILE_LOCKED) return false; // H2 will not open it either
                log.warn("The local database could not be looked at: {}", e.toString());
            } catch (RuntimeException e) {
                log.warn("The local database could not be looked at: {}", e.toString());
            }
            return true;
        }
    }

    /** Nothing was written to the database, and without this exception H2 would. */
    private static void stop(Path database, Exception reason) {
        long missing = 0;
        try {
            missing = Files.size(database) + MIN_FREE_TO_REPAIR - Files.getFileStore(database.toAbsolutePath().getParent()).getUsableSpace();
        } catch (IOException | RuntimeException e) { /* then the reason is not the space */ }
        log.error("The local database has to be corrected and could not be copied first. It was not opened or changed: {}", database, reason);
        boolean folder = folderUnusable(folder(database), reason), space = !folder && missing > 0;
        note(database, space ? Map.of("stopped", "space", "missingBytes", missing) : Map.of("stopped", folder ? "folder" : "copy"));
        throw new IllegalStateException("The local database could not be copied before correcting it ("
                + (space ? (missing >> 20) + 1 + " MB more are needed on the disk" : reason) + "). It was not changed: " + database);
    }

    /** Then trying again does not help until the user has moved the folder away. */
    private static boolean folderUnusable(Path folder, Exception reason) {
        if (linked(folder) || linked(folder.resolve(PENDING))) return true;
        if (Files.exists(folder) && !(Files.isDirectory(folder) && Files.isWritable(folder))) return true;
        return reason instanceof AccessDeniedException denied && denied.getFile() != null && Path.of(denied.getFile()).startsWith(folder);
    }

    /** Checked again here: a copy may have taken half a minute since the first check. */
    private static void mark(Path pending, String state) throws IOException {
        if (linked(pending.getParent())) throw new IOException(pending.getParent() + " is a link");
        Files.writeString(pending, state, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
    }

    static void ready(Path database) {
        Path pending = folder(database).resolve(PENDING);
        if (!linked(folder(database)) && !linked(pending)) delete(pending);
    }

    /** A symbolic link, or a Windows junction (a directory that is also "other"). */
    private static boolean linked(Path path) {
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isSymbolicLink() || attributes.isDirectory() && attributes.isOther();
        } catch (IOException e) {
            return false; // not there
        }
    }

    /** H2 puts {@code clean:1} into both header blocks as its last write and takes it out before the next one. */
    static boolean closedNormally(Path database) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(2 * HEADER_BLOCK);
        try (FileChannel channel = FileChannel.open(database, StandardOpenOption.READ)) {
            while (header.hasRemaining() && channel.read(header) >= 0) { /* until full or end of file */ }
        }
        for (int block = 0; block < 2; block++) {
            String text = new String(header.array(), block * HEADER_BLOCK, HEADER_BLOCK, StandardCharsets.ISO_8859_1);
            int end = text.indexOf('\n');
            if (end < 0 || !List.of(text.substring(0, end).split(",")).contains("clean:1")) return false;
        }
        return true;
    }

    private static void copy(Path database, Path target, Limits limits, Look look) throws IOException {
        long size = Files.size(database);
        var modified = Files.getLastModifiedTime(database);
        long free = Files.getFileStore(target.getParent()).getUsableSpace(), left = free - size;
        if (left < limits.minFreeAfter() && !(left >= MIN_FREE_TO_REPAIR && look.repairNeeded())) {
            throw new IOException((free >> 20) + " MB free, the file has " + (size >> 20) + " MB");
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        if (DesktopDatabaseLockGuard.heldElsewhere(database)) throw new IOException("the file is in use");
        Path half = target.resolveSibling(target.getFileName() + ".tmp");
        long start = System.nanoTime();
        boolean ours = true;
        try {
            var store = Files.getFileStore(database);
            if (limits.fastCopy() && "apfs".equals(store.type()) && store.equals(Files.getFileStore(target.getParent()))) {
                Files.copy(database, half, StandardCopyOption.COPY_ATTRIBUTES);
                Files.setPosixFilePermissions(half, PosixFilePermissions.fromString("rw-------"));
            } else {
                copyBytes(database, half, start + limits.maxTime().toNanos(), look);
            }
            if (DesktopDatabaseLockGuard.heldElsewhere(database) || Files.size(database) != size || Files.size(half) != size
                    || !Files.getLastModifiedTime(database).equals(modified)) {
                throw new IOException("the file changed while it was copied");
            }
            Files.move(half, target, StandardCopyOption.ATOMIC_MOVE);
            log.info("Copied the local database ({} MB) to {} in {} ms", size >> 20, target.getFileName(),
                    (System.nanoTime() - start) / 1_000_000);
        } catch (FileAlreadyExistsException e) {
            ours = false;
            throw e;
        } finally {
            if (ours && !linked(half.getParent()) && !linked(half)) Files.deleteIfExists(half);
        }
    }

    private static void copyBytes(Path from, Path to, long deadline, Look look) throws IOException {
        try (FileChannel in = FileChannel.open(from, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(to, Set.<OpenOption>of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                     ownerOnly(to.getParent(), "rw-------"))) {
            long size = in.size(), told = System.nanoTime();
            for (long done = 0; done < size; ) {
                long now = System.nanoTime();
                if ((now >= deadline || look.repairNeeded == Boolean.TRUE) && now - told >= 1_000_000_000L) {
                    told = now;
                    tellCopying(from, done, size);
                }
                if (now >= deadline && !look.repairNeeded()) throw new IOException("the copy was not finished in time");
                long moved = in.transferTo(done, Math.min(1L << 20, size - done), out);
                if (moved <= 0) throw new IOException("the file became shorter while it was copied");
                done += moved;
            }
        }
    }

    /** Read by the desktop shell, which waits for this backend as long as the file is a fresh one. */
    private static void tellCopying(Path database, long done, long size) {
        tell(copyingFile(database), Map.of("at", Instant.now().toString(), "done", done, "size", size));
    }

    /**
     * H2 reads through the whole file when it was not closed normally: minutes, with a large one on a slow disk or a
     * virus scanner at work. Says so for as long as it gets on, and no longer: a start that hangs is still ended.
     */
    static Thread tellReading(Path database, long everyMillis) {
        Thread thread = new Thread(() -> {
            RandomAccessStore last = null;
            long lastCount = 0;
            try {
                while (true) {
                    Thread.sleep(everyMillis);
                    RandomAccessStore store = RandomAccessStore.beingRead();
                    long count = store == null ? 0 : store.getReadCount();
                    if (store != null && store == last && count > lastCount) {
                        tell(readingFile(database), Map.of("at", Instant.now().toString()));
                    }
                    last = store;
                    lastCount = count;
                }
            } catch (InterruptedException e) {
                // the start is over
            } finally {
                delete(readingFile(database));
            }
        }, "database-reading");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void tell(Path file, Map<String, ?> progress) {
        try {
            Files.writeString(file, new ObjectMapper().writeValueAsString(progress));
        } catch (IOException | RuntimeException e) {
            log.warn("Could not say what the start is waiting for: {}", e.toString());
        }
    }

    private static boolean hasDailyOf(Path database, LocalDateTime now) throws IOException {
        String day = prefix(database) + STAMP.format(now).substring(0, 8);
        return copies(database, DAILY).stream().anyMatch(file -> file.getFileName().toString().startsWith(day));
    }

    /** Only files with exactly the names written here, newest first. */
    private static List<Path> copies(Path database, String kind) throws IOException {
        Path folder = folder(database);
        if (linked(folder) || !Files.isDirectory(folder)) return List.of();
        Pattern name = Pattern.compile(Pattern.quote(prefix(database)) + "(\\d{8}-\\d{6})-(?:" + kind + ")\\.mv\\.db");
        try (var files = Files.list(folder)) {
            return files.filter(file -> name.matcher(file.getFileName().toString()).matches() && !linked(file))
                    .sorted(Comparator.comparing((Path file) -> {
                        Matcher m = name.matcher(file.getFileName().toString());
                        return m.matches() ? m.group(1) : "";
                    }).reversed()).toList();
        }
    }

    private static void prune(Path database, String kind, int keep) throws IOException {
        for (Path old : copies(database, kind).stream().skip(keep).toList()) Files.deleteIfExists(old);
    }

    private static void clearHalfCopies(Path folder, String prefix) throws IOException {
        Pattern name = Pattern.compile(Pattern.quote(prefix) + "\\d{8}-\\d{6}-(?:" + DAILY + "|" + UNCLEAN + ")\\.mv\\.db\\.tmp");
        try (var files = Files.list(folder)) {
            for (Path half : files.filter(file -> name.matcher(file.getFileName().toString()).matches() && !linked(file)).toList()) Files.deleteIfExists(half);
        }
    }

    private static final String STORE_FAILURE = "org.h2.mvstore.MVStoreException";

    static boolean unreadable(Throwable failure) {
        boolean found = false;
        int depth = 0;
        for (Throwable cause = failure; cause != null && depth < 50; cause = cause.getCause(), depth++) {
            if (cause instanceof SQLException sql) {
                if (sql.getErrorCode() == IN_USE) return false;
                found |= UNREADABLE.contains(sql.getErrorCode());
            } else if (STORE_FAILURE.equals(cause.getClass().getName())) found = true;
        }
        return found;
    }

    static void noteUnreadable(Path database) {
        note(database, Map.of());
        log.error("The local database cannot be read. The app did not clear or replace it: {}. Copies: {}", database, folder(database));
    }

    /**
     * Read by the desktop shell (desktop/main/services/database-note.js): from our output, which reaches it with no
     * space left on the disk, and from the file, which a shell that did not start this backend can read too.
     */
    private static void note(Path database, Map<String, ?> more) {
        try {
            var latest = latestCopy(database);
            var note = new LinkedHashMap<String, Object>();
            note.put("at", Instant.now().toString());
            note.put("file", database.toString());
            note.put("backupDir", folder(database).toString());
            note.put("latestBackup", latest.map(file -> file.getFileName().toString()).orElse(null));
            note.putAll(more);
            System.out.println("AWD_DATABASE_NOTE " + new ObjectMapper().writer()
                    .with(JsonWriteFeature.ESCAPE_NON_ASCII).writeValueAsString(note));
            System.out.flush();
            Files.writeString(noteFile(database), new ObjectMapper().writeValueAsString(note));
        } catch (IOException | RuntimeException e) {
            log.warn("Could not leave a note about the local database: {}", e.toString());
        }
    }

    private static Optional<Path> latestCopy(Path database) {
        try { return copies(database, DAILY + "|" + UNCLEAN).stream().findFirst(); }
        catch (IOException | RuntimeException e) { return Optional.empty(); } // the folder may be what is wrong
    }

    static Path noteFile(Path database) { return database.resolveSibling(prefix(database).replaceFirst("-$", "") + ".unreadable.json"); }

    static Path copyingFile(Path database) { return database.resolveSibling(prefix(database).replaceFirst("-$", "") + ".copying.json"); }

    static Path readingFile(Path database) { return database.resolveSibling(prefix(database).replaceFirst("-$", "") + ".reading.json"); }

    static Path folder(Path database) { return database.resolveSibling(FOLDER); }

    private static String prefix(Path database) {
        return database.getFileName().toString().replaceFirst("\\.mv\\.db$", "") + "-";
    }

    private static void createPrivate(Path folder) throws IOException {
        if (Files.isDirectory(folder) && !linked(folder)) return;
        Files.createDirectory(folder, ownerOnly(folder.getParent(), "rwx------"));
    }

    /** Windows has no such permissions; there the user's profile folder is what keeps others out. */
    private static FileAttribute<?>[] ownerOnly(Path parent, String permissions) throws IOException {
        if (!Files.getFileStore(parent).supportsFileAttributeView("posix")) return new FileAttribute<?>[0];
        return new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))};
    }

    private static void delete(Path file) {
        try { Files.deleteIfExists(file); }
        catch (IOException | RuntimeException e) { log.warn("Could not remove {}: {}", file.getFileName(), e.toString()); }
    }
}
