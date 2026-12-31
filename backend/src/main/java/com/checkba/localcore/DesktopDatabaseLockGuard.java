// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * The desktop H2 file runs with AUTO_SERVER=FALSE (S2b, dev-board#2075). H2 then holds only the OS
 * lock on {@code local.mv.db}, which the kernel releases the moment a process dies, so a restart
 * after a crash or force-quit no longer waits ~2.5 s on {@code local.lock.db}, and no H2 TCP server
 * (user sa, empty password) listens on localhost.
 *
 * <p>Without AUTO_SERVER a second JVM can no longer attach to a backend that still holds the file.
 * Before any pool opens, this guard checks the OS lock. If another process holds it and the record
 * shows our own backend whose desktop shell is gone, the guard asks it to stop (SIGTERM on
 * macOS/Linux runs Spring's graceful shutdown). In every case it then waits up to {@link #GRACE} for
 * the file to be released (an old backend may still be closing). If it is not, startup fails with a
 * clear error; it never falls back to AUTO_SERVER=TRUE.
 */
public final class DesktopDatabaseLockGuard implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {
    private static final Logger log = LoggerFactory.getLogger(DesktopDatabaseLockGuard.class);
    static final Duration GRACE = Duration.ofSeconds(15);
    static final String RECORD_SUFFIX = ".backend";

    /** pid, parent pid (the desktop shell; -1 if none) and JVM start time of the backend owning the file. */
    record Owner(long pid, long parentPid, Instant started) {
        String encode() { return pid + " " + parentPid + " " + started.toEpochMilli() + "\n"; }

        static Optional<Owner> decode(String text) {
            try {
                String[] parts = text.trim().split(" ");
                return Optional.of(new Owner(Long.parseLong(parts[0]), Long.parseLong(parts[1]),
                        Instant.ofEpochMilli(Long.parseLong(parts[2]))));
            } catch (RuntimeException unreadable) { return Optional.empty(); }
        }

        static Owner self() {
            ProcessHandle me = ProcessHandle.current();
            long parent = parsePid(System.getenv(ParentProcessWatchdog.ENV));
            return new Owner(me.pid(), parent, me.info().startInstant().orElse(Instant.EPOCH));
        }
    }

    private boolean done;

    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 20; }

    @Override public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        if (done) return;
        done = true;
        ConfigurableEnvironment env = event.getEnvironment();
        if (!env.acceptsProfiles(Profiles.of("desktop"))
                || !env.getProperty("security.local-mode", Boolean.class, false)) return;
        Path database = mvFile(env.getProperty("spring.datasource.url"));
        if (database == null || !Files.isRegularFile(database)) return;
        acquire(database, Owner.self(), GRACE);
        DesktopDatabaseBackup.beforeOpen(database); // closed now, and H2 opens it only after this
    }

    /** Returns once no other process holds {@code database}; records {@code self} as its owner. */
    static void acquire(Path database, Owner self, Duration grace) {
        if (!heldElsewhere(database)) { record(database, self); return; }
        Optional<ProcessHandle> orphan = readOwner(database).flatMap(DesktopDatabaseLockGuard::orphanedBackend);
        if (orphan.isPresent()) {
            // Ask at once: if its watchdog already started the shutdown, a second SIGTERM changes nothing.
            log.warn("Local database is held by an orphaned {} backend (pid {}); asking it to stop", com.checkba.brand.BrandConfig.get().name(), orphan.get().pid());
            orphan.get().destroy(); // graceful: SIGTERM runs Spring's shutdown and closes H2
        } else {
            log.info("Local database is held by another process; waiting up to {} s for it to close", grace.toSeconds());
        }
        if (awaitRelease(database, grace)) { record(database, self); return; }
        throw new IllegalStateException("The local " + com.checkba.brand.BrandConfig.get().name() + " database is in use by another process"
                + readOwner(database).map(o -> " (pid " + o.pid() + ")").orElse("")
                + ". Quit any other " + com.checkba.brand.BrandConfig.get().name() + " window or backend and start again.");
    }

    /**
     * Our own backend that lost its desktop shell: the pid and JVM start time match the record, a shell was
     * recorded (AWD_PARENT_PID) and it is gone (its ParentProcessWatchdog should have stopped it, but it never reached ready
     * or is stuck in shutdown). A backend whose shell is alive belongs to another running window.
     */
    static Optional<ProcessHandle> orphanedBackend(Owner owner) {
        Optional<ProcessHandle> process = ProcessHandle.of(owner.pid()).filter(ProcessHandle::isAlive);
        if (process.isEmpty() || owner.pid() == ProcessHandle.current().pid()) return Optional.empty();
        if (!process.get().info().startInstant().map(owner.started()::equals).orElse(false)) return Optional.empty();
        // No recorded shell (a developer's manual run, a server profile): never ours to stop.
        if (owner.parentPid() <= 0) return Optional.empty();
        boolean shellAlive = ProcessHandle.of(owner.parentPid()).map(ProcessHandle::isAlive).orElse(false);
        return shellAlive ? Optional.empty() : process;
    }

    static boolean awaitRelease(Path database, Duration grace) {
        long deadline = System.nanoTime() + grace.toNanos();
        do {
            if (!heldElsewhere(database)) return true;
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        } while (System.nanoTime() < deadline);
        return !heldElsewhere(database);
    }

    /**
     * Probes H2's exclusive OS lock. Only safe before this JVM opens the file: POSIX releases every lock a
     * process holds on a file when any of its channels to that file closes, so never call it afterwards.
     */
    static boolean heldElsewhere(Path database) {
        try (FileChannel channel = FileChannel.open(database, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            if (lock == null) return true;
            lock.release();
            return false;
        } catch (OverlappingFileLockException sameJvm) {
            return false;
        } catch (IOException unreadable) {
            return false; // let H2 report the real problem when it opens the file
        }
    }

    static Path recordFile(Path database) {
        return database.resolveSibling(database.getFileName().toString().replaceFirst("\\.mv\\.db$", "") + RECORD_SUFFIX);
    }

    static Optional<Owner> readOwner(Path database) {
        try { return Owner.decode(Files.readString(recordFile(database), StandardCharsets.UTF_8)); }
        catch (IOException | RuntimeException missing) { return Optional.empty(); }
    }

    private static void record(Path database, Owner self) {
        Path file = recordFile(database);
        try {
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, self.encode(), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not record the local database owner: {}", e.toString());
        }
    }

    static Path mvFile(String url) {
        if (url == null || !url.startsWith("jdbc:h2:file:")) return null;
        try {
            Path base = Path.of(url.substring("jdbc:h2:file:".length()).split(";", -1)[0]);
            return base.isAbsolute() ? Path.of(base + ".mv.db").normalize() : null;
        } catch (RuntimeException invalid) { return null; }
    }

    private static long parsePid(String raw) {
        try { return raw == null ? -1 : Long.parseLong(raw.trim()); } catch (NumberFormatException e) { return -1; }
    }
}
