// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import com.checkba.service.optimizer.ProcessRunner;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Replaces a stored object by a clone of the project file with the same content, so both share their disk space
 * (dev-board#2792). This class owns the files of {@code project-N/replaced/}; {@code VersionSpaceService} decides.
 *
 * <pre>
 *   baseline    what the history contained before the first replacement; exists as long as a run is unfinished
 *   (hash)      the old copy of a replaced object
 *   (hash).new  a clone that has not been put in place yet
 *   checked     everything was found again; old copies are being deleted
 *   restoring   something was not found; old copies are being put back
 *   reserve     disk space that is only there to be given up when putting back meets a full disk
 * </pre>
 *
 * These notes say how far the work got. They never allow a deletion: an old copy is only deleted after the file in
 * its place was read under the project lock and has the checksum that is its name.
 *
 * The object's own path holds a complete copy at every moment. Every step that adds or removes a name here runs
 * under the project lock and stops when {@code baseline} is gone: then the history itself was deleted.
 * There is no clean-up in {@code finally}: a crash must leave the same files as an error does, and
 * {@link #pending} finds them.
 */
public final class VersionObjectSharing {

    /** Commits that lead to every version, and every object with whether it was intact at the start. */
    public record Baseline(List<String> tips, Map<ObjectRef, Boolean> objects) {}

    /** The history was deleted, or version recording was switched off, while this was running. */
    public static final class HistoryGone extends IOException {
        HistoryGone() { super("Version history was removed"); }
    }

    /** There is not enough free space to be sure that everything could be put back. Nothing was changed. */
    public static final class NoRoom extends IOException {
        NoRoom(IOException cause) { super("Not enough free disk space to begin", cause); }
    }

    interface Action { void run() throws IOException; }

    interface Opener { FileChannel open(Path path) throws IOException; }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VersionObjectSharing.class);
    private static final String HEADER = "awd-replaced 2", SUM = "sum ";
    /**
     * On a full APFS volume even a rename fails. Measured on a small full volume: giving up 64 KB did not help, 1 MB
     * was enough to put back 6 files and also 3000 files (dev-board#2792). This is 16 times as much.
     */
    static final int RESERVE_BYTES = 16 << 20;
    private static final Pattern TIP = Pattern.compile("tip ([0-9a-f]{40}|[0-9a-f]{64})"),
            OBJECT = Pattern.compile("object ([0-9a-f]{64}) ([0-9]{1,18}) (ok|bad)");
    private static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");

    private final LocalVersionObjectStore store;
    private final BiConsumer<Long, Runnable> projectLock;
    private Consumer<String> step = name -> {};
    private Opener opener = path -> FileChannel.open(path, StandardOpenOption.READ);

    public VersionObjectSharing(LocalVersionObjectStore store, BiConsumer<Long, Runnable> projectLock) {
        this.store = store;
        this.projectLock = projectLock;
    }

    /** Called with the name of each step, so a test can stop there like a power cut. */
    public void onStep(Consumer<String> step) { this.step = step; }

    void setOpenerForTest(Opener opener) { this.opener = opener; }

    public boolean canShare(long projectId, Path projectFolder) throws IOException {
        Path root = store.projectRoot(projectId);
        return Files.isDirectory(projectFolder) && Files.isDirectory(root.resolve("sha256"), LinkOption.NOFOLLOW_LINKS)
                && store.cloner().canClone(projectFolder, root);
    }

    /** True when this object and this file are known to share their space already. */
    public boolean isShared(long projectId, ObjectRef object, Path file) throws IOException {
        return store.sharedLines(projectId).contains(store.sharedLine(projectId, object, file));
    }

    /** True when an earlier run was interrupted: {@link #restoring}, or its result still has to be checked. */
    public boolean pending(long projectId) {
        return Files.isDirectory(store.keptRoot(projectId), LinkOption.NOFOLLOW_LINKS);
    }

    public boolean restoring(long projectId) { return exists(store.keptRoot(projectId).resolve("restoring")); }

    /**
     * Null when the run was interrupted before the baseline was complete; then nothing had been replaced.
     * Anything unexpected in it is an error, and the caller then puts everything back.
     */
    public Baseline baseline(long projectId) throws IOException {
        Path file = store.keptRoot(projectId).resolve("baseline");
        if (!exists(file)) return null;
        String text = Files.readString(file);
        int end = text.lastIndexOf(SUM);
        if (end < 0 || !text.substring(end).equals(sumLine(text.substring(0, end)))) throw new IOException("Damaged baseline");
        List<String> lines = text.substring(0, end).lines().toList();
        if (lines.isEmpty() || !lines.get(0).equals(HEADER)) throw new IOException("Unknown baseline");
        java.util.Set<String> tips = new java.util.LinkedHashSet<>(), names = new java.util.HashSet<>();
        Map<ObjectRef, Boolean> objects = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            var tip = TIP.matcher(line);
            var object = OBJECT.matcher(line);
            boolean valid;
            if (tip.matches()) valid = tips.add(tip.group(1));
            else {
                valid = object.matches() && names.add(object.group(1));
                if (valid) objects.put(new ObjectRef(object.group(1), Long.parseLong(object.group(2))), object.group(3).equals("ok"));
            }
            if (!valid) throw new IOException("Unreadable baseline");
        }
        return new Baseline(List.copyOf(tips), objects);
    }

    private static String sumLine(String text) throws IOException {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return SUM + LocalVersionObjectStore.fingerprint(new java.io.ByteArrayInputStream(bytes)).sha256() + "\n";
    }

    /**
     * Writes down what is there now and occupies the reserve. Nothing may be replaced before both are on disk.
     *
     * @throws NoRoom when the reserve cannot be had; then nothing is left behind
     */
    public void begin(long projectId, Baseline baseline) throws IOException {
        StringBuilder text = new StringBuilder(HEADER + "\n");
        baseline.tips().forEach(tip -> text.append("tip ").append(tip).append('\n'));
        baseline.objects().forEach((object, intact) -> text.append("object ").append(object.sha256()).append(' ')
                .append(object.size()).append(intact ? " ok" : " bad").append('\n'));
        text.append(sumLine(text.toString()));
        locked(projectId, () -> {
            Path root = store.projectRoot(projectId), kept = store.keptRoot(projectId);
            store.requireSafeParents(kept);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new HistoryGone();
            if (freeSpace(projectId) < 2L * RESERVE_BYTES) throw new NoRoom(null);
            Files.createDirectories(kept);
            try {
                writeReserve(kept.resolve("reserve"));
                Path temporary = kept.resolve("baseline.tmp");
                Files.writeString(temporary, text);
                sync(temporary);
                Files.move(temporary, kept.resolve("baseline"), StandardCopyOption.ATOMIC_MOVE);
                sync(kept);
                sync(root);
            } catch (IOException e) {
                boolean full = isDiskFull(projectId, e);
                try { finish(projectId); } catch (IOException left) { e.addSuppressed(left); }   // the next start removes it
                throw full ? new NoRoom(e) : e;
            }
        });
    }

    /** Random bytes, so that no file system stores less than this. */
    private void writeReserve(Path reserve) throws IOException {
        byte[] block = new byte[1 << 20];
        new java.util.Random().nextBytes(block);
        try (var out = Files.newOutputStream(reserve)) {
            for (int written = 0; written < RESERVE_BYTES; written += block.length) out.write(block);
        }
        sync(reserve);
    }

    /**
     * Replaces one object. The clone is hashed and gets the old copy's attributes first, without the lock; saving
     * waits only for the two renames.
     *
     * @return false when nothing was replaced, for example because the project file has just changed
     */
    public boolean replace(long projectId, ObjectRef object, Path file) throws IOException {
        Path main = store.path(projectId, object.sha256());
        Path kept = store.keptRoot(projectId).resolve(object.sha256());
        Path clone = store.keptRoot(projectId).resolve(object.sha256() + ".new");
        boolean[] cloned = {false};
        locked(projectId, () -> {
            requireBaseline(projectId);
            Files.deleteIfExists(clone);
            cloned[0] = store.cloner().clone(file, clone);
        });
        step.accept("cloned");
        // The attributes come first: what is hashed here is exactly what is put in place.
        boolean same;
        try {
            same = cloned[0] && takeAttributes(main, clone) && object.equals(fingerprint(clone));
            if (same) {
                Files.setPosixFilePermissions(clone, Files.getPosixFilePermissions(main));
                sync(clone);
            }
        } catch (NoSuchFileException e) {
            same = false;   // the history may be gone; the next locked step finds out
        }
        if (!same) {
            locked(projectId, () -> { requireBaseline(projectId); Files.deleteIfExists(clone); });
            return false;
        }
        locked(projectId, () -> {
            requireBaseline(projectId);
            store.markClones(projectId);
            sync(store.projectRoot(projectId));
            Files.createLink(kept, main);
            sync(kept.getParent());
            step.accept("kept");
            Files.move(clone, main, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sync(main.getParent());
        });
        step.accept("replaced");
        return true;
    }

    /** Names of the objects whose old copy is still here. */
    public List<String> kept(long projectId) throws IOException {
        if (!pending(projectId)) return List.of();
        try (var files = Files.list(store.keptRoot(projectId))) {
            return files.map(p -> p.getFileName().toString()).filter(n -> n.matches("[0-9a-f]{64}")).sorted().toList();
        }
    }

    /**
     * Deletes the old copies, each one only after the file in its place was read again just before.
     * Call this right after the whole baseline was found again. {@code checked} is written first, but it is never a
     * reason to delete: after an interruption the caller reads everything again.
     *
     * @return false when a file is not what its name says; the old copies that are still here must then be put back
     */
    public boolean deleteKept(long projectId, Map<String, Path> sharedWith) throws IOException {
        locked(projectId, () -> {
            requireBaseline(projectId);
            withRoom(projectId, () -> mark(projectId, "checked"));
        });
        step.accept("checked");
        for (String name : kept(projectId)) {
            boolean[] good = {false};
            locked(projectId, () -> {
                requireBaseline(projectId);
                Path file = sharedWith.get(name), main = store.path(projectId, name);
                good[0] = intact(main, name);
                if (!good[0]) return;
                if (file != null && exists(file)) {
                    ObjectRef object = new ObjectRef(name, Files.size(main));
                    withRoom(projectId, () -> store.recordShared(projectId, object, file));
                }
                Files.delete(store.keptRoot(projectId).resolve(name));
            });
            if (!good[0]) {
                log.warn("A version object went bad after the check: project={}, object={}", projectId, name);
                return false;
            }
            step.accept("deleted");
        }
        finish(projectId);
        return true;
    }

    /**
     * Puts every old copy back. Can be interrupted and started again at any point.
     *
     * @return false when an old copy and the present one are both unreadable; both are then left as they are
     */
    public boolean putBack(long projectId) throws IOException {
        locked(projectId, () -> {
            if (!pending(projectId)) throw new HistoryGone();
            withRoom(projectId, () -> mark(projectId, "restoring"));
        });
        step.accept("restoring");
        boolean[] complete = {true};
        for (String name : kept(projectId)) {
            Path kept = store.keptRoot(projectId).resolve(name), main = store.path(projectId, name);
            locked(projectId, () -> {
                if (!exists(kept)) throw new HistoryGone();
                // Two names of one file: the clone was never put in place, and a rename would do nothing.
                boolean same = exists(main) && Files.isSameFile(kept, main);
                if (!same && intact(kept, name)) {
                    withRoom(projectId, () -> Files.createDirectories(main.getParent()));
                    withRoom(projectId, () -> Files.move(kept, main, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
                } else if (intact(main, name)) {
                    withRoom(projectId, () -> Files.delete(kept));
                } else {
                    log.error("Neither copy of a version object is readable: project={}, object={}", projectId, name);
                    complete[0] = false;
                }
            });
            step.accept("put back");
        }
        // An earlier attempt may have moved files without getting this far, so all folders are synced, not only today's.
        locked(projectId, () -> {
            for (Path folder : folders(projectId)) withRoom(projectId, () -> sync(folder));
        });
        if (complete[0]) finish(projectId);
        else locked(projectId, () -> Files.deleteIfExists(store.keptRoot(projectId).resolve("reserve")));
        return complete[0];
    }

    private List<Path> folders(long projectId) throws IOException {
        Path all = store.projectRoot(projectId).resolve("sha256");
        if (!Files.isDirectory(all, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> folders = new ArrayList<>(List.of(all));
        try (var files = Files.list(all)) {
            files.filter(f -> Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)).forEach(folders::add);
        }
        return folders;
    }

    /** Removes the notes of a run whose old copies are all gone. */
    public void finish(long projectId) throws IOException {
        locked(projectId, () -> {
            Path root = store.keptRoot(projectId);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
            if (!kept(projectId).isEmpty()) throw new IOException("Old copies are still here");
            // No old copy is left, so after a crash in between any remaining note leads back to here.
            if (Files.deleteIfExists(root.resolve("reserve"))) sync(root);
            try (var files = Files.list(root)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(root);
            sync(root.getParent());
        });
    }

    /**
     * Runs one small change to the disk. When it fails, the reserve is given up and it is tried once more. The kind
     * of error is not looked at, because its text depends on the system's language. If it fails again, everything
     * stays as it is for a later attempt.
     */
    private void withRoom(long projectId, Action action) throws IOException {
        try {
            action.run();
        } catch (IOException e) {
            Path reserve = store.keptRoot(projectId).resolve("reserve");
            if (!exists(reserve)) throw e;
            log.warn("The reserved disk space is given up: project={}", projectId, e);
            Files.delete(reserve);
            sync(reserve.getParent());   // APFS returns the space with this, not with the deletion
            action.run();
        }
    }

    /** True when it is worth trying again after a full disk. */
    public boolean hasRoom(long projectId) {
        try { return freeSpace(projectId) >= RESERVE_BYTES; } catch (IOException e) { return false; }
    }

    public boolean isDiskFull(long projectId, Throwable error) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof HistoryGone) return false;
            if (String.valueOf(e.getMessage()).contains("No space left on device")) return true;
        }
        try { return freeSpace(projectId) < RESERVE_BYTES; } catch (IOException e) { return false; }
    }

    private long freeSpace(long projectId) throws IOException {
        return Files.getFileStore(store.projectRoot(projectId)).getUsableSpace();
    }

    private void requireBaseline(long projectId) throws IOException {
        if (!exists(store.keptRoot(projectId).resolve("baseline"))) throw new HistoryGone();
    }

    private void mark(long projectId, String name) throws IOException {
        Path file = store.keptRoot(projectId).resolve(name);
        Files.writeString(file, "");
        sync(file);
        sync(file.getParent());
    }

    private void locked(long projectId, Action action) throws IOException {
        try {
            projectLock.accept(projectId, () -> {
                try { action.run(); } catch (IOException e) { throw new UncheckedIOException(e); }
            });
        } catch (UncheckedIOException e) { throw e.getCause(); }
    }

    /** A clone brings the project file's attributes along; the store's file must keep looking like the old copy. */
    private static boolean takeAttributes(Path old, Path clone) throws IOException {
        if (MAC) {
            run("/usr/bin/chflags", "nohidden", clone.toString());
            if (!acl(clone).equals(acl(old))) {
                run("/bin/chmod", "-N", clone.toString());
                if (!acl(clone).equals(acl(old))) return false;
            }
            for (String name : attributes(clone)) run("/usr/bin/xattr", "-d", name, clone.toString());
            for (String name : attributes(old)) {
                run("/usr/bin/xattr", "-wx", name, run("/usr/bin/xattr", "-px", name, old.toString()).replaceAll("\\s", ""),
                        clone.toString());
            }
            if (!attributes(clone).equals(attributes(old))) return false;
        }
        Files.setPosixFilePermissions(clone, PosixFilePermissions.fromString("rw-------"));
        var times = Files.readAttributes(old, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        var target = Files.getFileAttributeView(clone, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        target.setTimes(times.lastModifiedTime(), null, null);
        if (!MAC) return true;
        // Last, because a modification time before the creation time moves the creation time as well.
        target.setTimes(null, null, times.creationTime());
        return target.readAttributes().creationTime().equals(times.creationTime());
    }

    /** Without the one that the system itself puts on every file. */
    private static List<String> attributes(Path file) throws IOException {
        return run("/usr/bin/xattr", file.toString()).lines()
                .filter(n -> !n.isBlank() && !n.equals("com.apple.provenance")).sorted().toList();
    }

    private static List<String> acl(Path file) throws IOException {
        return run("/bin/ls", "-lde", file.toString()).lines().skip(1).map(String::strip).filter(l -> !l.isEmpty()).toList();
    }

    private static String run(String... command) throws IOException {
        var result = new ProcessRunner.Default().run(List.of(command), null, 60);
        if (result.exitCode() != 0) throw new IOException(command[0] + " failed: " + result.exitCode());
        return result.stdout();
    }

    private static boolean intact(Path file, String sha256) {
        try { return fingerprint(file).sha256().equals(sha256); } catch (IOException e) { return false; }
    }

    private static ObjectRef fingerprint(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return LocalVersionObjectStore.fingerprint(in);
        }
    }

    private static boolean exists(Path path) { return Files.exists(path, LinkOption.NOFOLLOW_LINKS); }

    /** Works for a file and for a folder; a folder's names are only safe after its own sync. */
    private void sync(Path path) throws IOException {
        try (var channel = opener.open(path)) { channel.force(true); }
    }
}
