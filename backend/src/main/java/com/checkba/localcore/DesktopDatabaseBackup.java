// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.mvstore.MVStore;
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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Copies of the desktop H2 file (dev-board#3130). {@link DesktopDatabaseLockGuard} calls {@link #beforeOpen} once
 * no process holds the file and before H2 opens it, so a copy is always of a closed database. One is taken when the
 * last run did not close the database (a killed backend can leave tables and indexes from different moments) or H2
 * has to scan the whole file, and one on the first normal start of a day.
 *
 * <p>Links are not followed: a linked database file, backup folder or file in it means no copy and nothing deleted.
 *
 * <p>A copy never stops or fails a start. Nothing here repairs, replaces or restores the database: when it cannot be
 * read, a note next to it tells the desktop shell where the file and the copies are.
 */
public final class DesktopDatabaseBackup implements ApplicationListener<SpringApplicationEvent>, Ordered {
    private static final Logger log = LoggerFactory.getLogger(DesktopDatabaseBackup.class);
    static final String FOLDER = "database-backups";
    /** Exists from {@link #beforeOpen} until the application is ready; {@link #UNCLEAN} once such a copy was taken. */
    private static final String PENDING = ".start-pending";
    private static final String DAILY = "daily", UNCLEAN = "unclean";
    private static final int KEEP_DAILY = 3, KEEP_UNCLEAN = 2;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** H2 writes its file header twice, one 4096-byte block each. */
    private static final int HEADER_BLOCK = 4096;
    /** H2: file corrupted, row missing from an index (read / delete), I/O error, internal error. */
    private static final Set<Integer> UNREADABLE = Set.of(90030, 90143, 90112, 90028, 90031, 50000);
    private static final int IN_USE = 90020;

    /**
     * {@code fastCopy}: APFS clones a file of any size at once (the JDK does it only with COPY_ATTRIBUTES);
     * elsewhere the bytes are copied until {@code maxTime}.
     */
    record Limits(long minFreeAfter, Duration maxTime, boolean fastCopy) {
        // The shell gives the backend 120 s to start; a normal start takes under 20 s.
        static final Limits DEFAULT = new Limits(2L << 30, Duration.ofSeconds(30), true);
    }

    private Path database;

    /** Before the lock guard, so that a note of an earlier start never survives into this one. */
    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 19; }

    @Override public void onApplicationEvent(SpringApplicationEvent event) {
        if (event instanceof ApplicationEnvironmentPreparedEvent prepared && database == null) {
            var env = prepared.getEnvironment();
            if (!env.acceptsProfiles(Profiles.of("desktop"))
                    || !env.getProperty("security.local-mode", Boolean.class, false)) return;
            database = DesktopDatabaseLockGuard.mvFile(env.getProperty("spring.datasource.url"));
            if (database != null) delete(noteFile(database));
        } else if (event instanceof ApplicationReadyEvent && database != null) {
            ready(database);
        } else if (event instanceof ApplicationFailedEvent failed && database != null && unreadable(failed.getException())) {
            noteUnreadable(database);
        }
    }

    static void beforeOpen(Path database) { beforeOpen(database, LocalDateTime.now(), Limits.DEFAULT); }

    static void beforeOpen(Path database, LocalDateTime now, Limits limits) {
        try {
            Path folder = folder(database);
            Path pending = folder.resolve(PENDING);
            for (Path path : List.of(database, folder, pending)) {
                if (!linked(path)) continue;
                log.warn("No copy of the local database: {} is a link", path);
                return;
            }
            createPrivate(folder);
            clearHalfCopies(folder, prefix(database));
            // The last start never became ready: the database may be the reason. Keep one copy of that state and
            // no more, or restart after restart would push the good copies out.
            boolean lastStartFailed = Files.exists(pending);
            String state = lastStartFailed ? Files.readString(pending) : "";
            boolean unclean = !closedNormally(database) || needsFullScan(database);
            boolean wanted = unclean ? !state.equals(UNCLEAN)
                    : !lastStartFailed && !hasDailyOf(database, now);
            if (!lastStartFailed) mark(pending, "");
            if (!wanted) return;
            String kind = unclean ? UNCLEAN : DAILY;
            if (copy(database, folder.resolve(prefix(database) + STAMP.format(now) + "-" + kind + ".mv.db"), limits)) {
                if (unclean) mark(pending, UNCLEAN);
                prune(database, kind, unclean ? KEEP_UNCLEAN : KEEP_DAILY);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Could not copy the local database before opening it: {}", e.toString());
        }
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

    /** Closed normally, but the file lists two chunks at the same position: H2 will scan all of it and correct the list. */
    private static boolean needsFullScan(Path database) {
        try (MVStore store = new MVStore.Builder().fileName(database.toString()).readOnly().open()) {
            if (!((RandomAccessStore) store.getFileStore()).isOverlapping()) return false;
            log.warn("The local database was closed normally but lists two chunks at the same position: scanning the whole file");
            return true;
        } catch (RuntimeException e) {
            return false; // H2 cannot open it either, and then writes nothing
        }
    }

    private static boolean copy(Path database, Path target, Limits limits) throws IOException {
        long size = Files.size(database);
        var modified = Files.getLastModifiedTime(database);
        long free = Files.getFileStore(target.getParent()).getUsableSpace();
        if (free - size < limits.minFreeAfter()) {
            log.warn("No copy of the local database: {} MB free, the file has {} MB", free >> 20, size >> 20);
            return false;
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            log.warn("No copy of the local database: {} already exists", target.getFileName());
            return false;
        }
        if (DesktopDatabaseLockGuard.heldElsewhere(database)) return false;
        Path half = target.resolveSibling(target.getFileName() + ".tmp");
        long start = System.nanoTime();
        boolean ours = true;
        try {
            var store = Files.getFileStore(database);
            if (limits.fastCopy() && "apfs".equals(store.type()) && store.equals(Files.getFileStore(target.getParent()))) {
                Files.copy(database, half, StandardCopyOption.COPY_ATTRIBUTES);
                Files.setPosixFilePermissions(half, PosixFilePermissions.fromString("rw-------"));
            } else if (!copyBytes(database, half, start + limits.maxTime().toNanos())) {
                log.warn("No copy of the local database: not finished after {} s", limits.maxTime().toSeconds());
                return false;
            }
            if (DesktopDatabaseLockGuard.heldElsewhere(database) || Files.size(database) != size || Files.size(half) != size
                    || !Files.getLastModifiedTime(database).equals(modified)) {
                log.warn("No copy of the local database: the file changed meanwhile");
                return false;
            }
            Files.move(half, target, StandardCopyOption.ATOMIC_MOVE);
            log.info("Copied the local database ({} MB) to {} in {} ms", size >> 20, target.getFileName(),
                    (System.nanoTime() - start) / 1_000_000);
            return true;
        } catch (FileAlreadyExistsException e) {
            ours = false;
            throw e;
        } finally {
            if (ours && !linked(half.getParent()) && !linked(half)) Files.deleteIfExists(half);
        }
    }

    private static boolean copyBytes(Path from, Path to, long deadline) throws IOException {
        try (FileChannel in = FileChannel.open(from, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(to, Set.<OpenOption>of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                     ownerOnly(to.getParent(), "rw-------"))) {
            long size = in.size();
            for (long done = 0; done < size; ) {
                if (System.nanoTime() >= deadline) return false;
                long moved = in.transferTo(done, Math.min(8L << 20, size - done), out);
                if (moved <= 0) return false;
                done += moved;
            }
            return true;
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

    /** Read by the desktop shell (desktop/main/services/database-note.js). */
    static void noteUnreadable(Path database) {
        try {
            var latest = copies(database, DAILY + "|" + UNCLEAN).stream().findFirst();
            var note = new LinkedHashMap<String, Object>();
            note.put("at", Instant.now().toString());
            note.put("file", database.toString());
            note.put("backupDir", folder(database).toString());
            note.put("latestBackup", latest.map(file -> file.getFileName().toString()).orElse(null));
            Files.writeString(noteFile(database), new ObjectMapper().writeValueAsString(note));
            log.error("The local database cannot be read. The app did not clear or replace it: {}. Copies: {}", database, folder(database));
        } catch (IOException | RuntimeException e) {
            log.warn("Could not note the unreadable local database: {}", e.toString());
        }
    }

    static Path noteFile(Path database) { return database.resolveSibling(prefix(database).replaceFirst("-$", "") + ".unreadable.json"); }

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
