// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Remembers what a repository looked like after its last repack, so the nightly job can leave it alone while nothing
 * changed (dev-board#2792). Compared are the branches, the pack files and the loose objects; no content is read.
 *
 * <p>JGit deletes some leftovers only from a certain age: a replaced pack from one hour, an unreachable loose object
 * from two weeks. While any are left, the stamp also carries the moment from which one more repack is due. Half-written
 * packs do not need a repack, see {@link #deleteUnfinishedPacks}. Reflogs are not compared: our repositories have none.
 */
final class RepoGcStamp {
    private static final String FILE = "awd-gc-stamp";
    private static final Duration REPLACED_PACK_WAIT = Duration.ofHours(1);     // gc.prunePackExpire default
    private static final Duration LOOSE_OBJECT_WAIT = Duration.ofDays(15);      // gc.pruneExpire default + 1 day
    private static final Duration UNFINISHED_PACK_WAIT = Duration.ofDays(1);    // the age JGit itself uses
    private static final Duration GC_LOCK_WAIT = Duration.ofHours(12);          // JGit then takes over an old gc.pid
    private static final String KEPT = " kept";

    private RepoGcStamp() {}

    static boolean isCurrent(Repository repo, Instant now) throws IOException {
        Path file = file(repo);
        if (!Files.isRegularFile(file)) return false;
        List<String> lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);   // reads damaged bytes too
        if (lines.size() != 2 || !lines.get(0).equals(fingerprint(repo))) return false;
        try {
            return now.toEpochMilli() < Long.parseLong(lines.get(1));
        } catch (NumberFormatException damaged) {
            return false;
        }
    }

    /**
     * Deletes the half-written packs of a repack that was killed; they can be as large as the repository. JGit does the
     * same, but only at the end of the next repack, which may not be needed, or may not fit on the disk because of them.
     *
     * <p>Age alone does not prove that a pack was given up: after a clock change a running repack looks old too. So this
     * holds JGit's own lock, the system lock on {@code gc.pid}, and deletes nothing when it cannot have it.
     */
    static void deleteUnfinishedPacks(Repository repo, Instant now) throws IOException {
        Path dir = repo.getDirectory().toPath().resolve("objects").resolve("pack");
        if (unfinishedPacks(dir, now).isEmpty()) return;
        Path pid = repo.getDirectory().toPath().resolve("gc.pid");
        if (changedAfter(pid, now.minus(GC_LOCK_WAIT))) return;
        boolean leftOver = Files.exists(pid);
        Object file = leftOver ? fileKey(pid) : null;
        try (FileChannel channel = FileChannel.open(pid, StandardOpenOption.WRITE,
                leftOver ? LinkOption.NOFOLLOW_LINKS : StandardOpenOption.CREATE_NEW);
             FileLock lock = channel.tryLock()) {
            // Another cleanup can have ended, and a third one begun with a new gc.pid, since the file was opened.
            if (lock == null || leftOver && !Objects.equals(file, fileKey(pid))) return;
            try {
                for (Path f : unfinishedPacks(dir, now)) Files.deleteIfExists(f);
            } finally {
                Files.deleteIfExists(pid);   // while the lock is still held, so it cannot be somebody else's new file
            }
        } catch (OverlappingFileLockException | FileAlreadyExistsException | NoSuchFileException busy) {
            // Another cleanup is running, or just began or ended. Tried again the next night.
        }
    }

    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    private static List<Path> unfinishedPacks(Path dir, Instant now) throws IOException {
        List<Path> old = new ArrayList<>();
        if (!Files.isDirectory(dir)) return old;
        try (var files = Files.newDirectoryStream(dir, "gc_*_tmp")) {
            for (Path f : files) if (!changedAfter(f, now.minus(UNFINISHED_PACK_WAIT))) old.add(f);
        }
        return old;
    }

    private static boolean changedAfter(Path file, Instant moment) throws IOException {
        return Files.exists(file) && Files.getLastModifiedTime(file).toInstant().isAfter(moment);
    }

    /** Call only after a successful repack. {@code packsBefore} comes from {@link #packs} right before it. */
    static void write(Repository repo, Map<String, String> packsBefore, Instant now) throws IOException {
        long recheckAt = Long.MAX_VALUE;
        if (!looseObjects(repo).isEmpty()) recheckAt = now.plus(LOOSE_OBJECT_WAIT).toEpochMilli();
        // A pack the repack did not write is one that was replaced but is still too young to delete, or a protected one.
        if (packs(repo).entrySet().stream().anyMatch(p -> !p.getValue().endsWith(KEPT)
                && p.getValue().equals(packsBefore.get(p.getKey())))) {
            recheckAt = now.plus(REPLACED_PACK_WAIT).toEpochMilli();
        }
        Path file = file(repo);
        Path temporary = file.resolveSibling(FILE + ".tmp");
        Files.writeString(temporary, fingerprint(repo) + "\n" + recheckAt + "\n");
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Pack file name to size, write time and whether a .keep file protects it. */
    static Map<String, String> packs(Repository repo) throws IOException {
        Map<String, String> packs = new TreeMap<>();
        Path dir = repo.getDirectory().toPath().resolve("objects").resolve("pack");
        if (!Files.isDirectory(dir)) return packs;
        try (var files = Files.newDirectoryStream(dir, "*.pack")) {
            for (Path f : files) {
                String name = f.getFileName().toString();
                boolean kept = Files.exists(f.resolveSibling(name.replaceFirst("pack$", "keep")));
                packs.put(name, Files.size(f) + " " + Files.getLastModifiedTime(f) + (kept ? KEPT : ""));
            }
        }
        return packs;
    }

    private static List<String> looseObjects(Repository repo) throws IOException {
        List<String> names = new ArrayList<>();
        Path objects = repo.getDirectory().toPath().resolve("objects");
        try (var dirs = Files.newDirectoryStream(objects, "[0-9a-f][0-9a-f]")) {
            for (Path dir : dirs) {
                try (var files = Files.newDirectoryStream(dir)) {
                    for (Path f : files) names.add(dir.getFileName() + "/" + f.getFileName());
                }
            }
        }
        names.sort(null);
        return names;
    }

    private static String fingerprint(Repository repo) throws IOException {
        List<String> state = new ArrayList<>();
        Ref head = repo.exactRef(Constants.HEAD);
        if (head != null) state.add("HEAD " + head.getTarget().getName() + " " + head.getObjectId());
        for (Ref ref : repo.getRefDatabase().getRefs()) state.add(ref.getName() + " " + ref.getObjectId());
        state.sort(null);
        packs(repo).forEach((name, sizeAndTime) -> state.add(name + " " + sizeAndTime));
        state.addAll(looseObjects(repo));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", state).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path file(Repository repo) {
        return repo.getDirectory().toPath().resolve(FILE);
    }
}
