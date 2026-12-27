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
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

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
 * </pre>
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

    interface Action { void run() throws IOException; }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VersionObjectSharing.class);
    private static final String HEADER = "awd-replaced 1", END = "end";
    private static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");

    private final LocalVersionObjectStore store;
    private final BiConsumer<Long, Runnable> projectLock;
    private Consumer<String> step = name -> {};

    public VersionObjectSharing(LocalVersionObjectStore store, BiConsumer<Long, Runnable> projectLock) {
        this.store = store;
        this.projectLock = projectLock;
    }

    /** Called with the name of each step, so a test can stop there like a power cut. */
    public void onStep(Consumer<String> step) { this.step = step; }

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

    /** Null when the run was interrupted before the baseline was complete; then nothing had been replaced. */
    public Baseline baseline(long projectId) throws IOException {
        Path file = store.keptRoot(projectId).resolve("baseline");
        if (!exists(file)) return null;
        List<String> lines = Files.readAllLines(file);
        if (lines.size() < 2 || !lines.get(0).equals(HEADER) || !lines.get(lines.size() - 1).equals(END)) {
            throw new IOException("Unreadable baseline");
        }
        List<String> tips = new ArrayList<>();
        Map<ObjectRef, Boolean> objects = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size() - 1)) {
            String[] part = line.split(" ");
            if (part[0].equals("tip") && part.length == 2) tips.add(part[1]);
            else if (part[0].equals("object") && part.length == 4) {
                objects.put(new ObjectRef(part[1], Long.parseLong(part[2])), part[3].equals("ok"));
            } else throw new IOException("Unreadable baseline");
        }
        return new Baseline(tips, objects);
    }

    /** Writes down what is there now. Nothing may be replaced before this is on disk. */
    public void begin(long projectId, Baseline baseline) throws IOException {
        List<String> lines = new ArrayList<>(List.of(HEADER));
        baseline.tips().forEach(tip -> lines.add("tip " + tip));
        baseline.objects().forEach((object, intact) ->
                lines.add("object " + object.sha256() + " " + object.size() + (intact ? " ok" : " bad")));
        lines.add(END);
        locked(projectId, () -> {
            Path root = store.projectRoot(projectId), kept = store.keptRoot(projectId);
            store.requireSafeParents(kept);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new HistoryGone();
            Files.createDirectories(kept);
            Path temporary = kept.resolve("baseline.tmp");
            Files.write(temporary, lines);
            sync(temporary);
            Files.move(temporary, kept.resolve("baseline"), StandardCopyOption.ATOMIC_MOVE);
            sync(kept);
            sync(root);
        });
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
     * Deletes the old copies. Only call this right after the whole baseline was found again by reading it.
     * {@code checked} is written first, but it is never a reason to delete: after an interruption the caller
     * reads everything again.
     */
    public void deleteKept(long projectId, Map<String, Path> sharedWith) throws IOException {
        locked(projectId, () -> {
            requireBaseline(projectId);
            mark(projectId, "checked");
        });
        step.accept("checked");
        for (String name : kept(projectId)) {
            locked(projectId, () -> {
                requireBaseline(projectId);
                Path file = sharedWith.get(name), main = store.path(projectId, name);
                if (file != null && exists(file)) store.recordShared(projectId, new ObjectRef(name, Files.size(main)), file);
                Files.delete(store.keptRoot(projectId).resolve(name));
            });
            step.accept("deleted");
        }
        finish(projectId);
    }

    /**
     * Puts every old copy back. Can be interrupted and started again at any point.
     *
     * @return false when an old copy and the present one are both unreadable; both are then left as they are
     */
    public boolean putBack(long projectId) throws IOException {
        locked(projectId, () -> {
            if (!pending(projectId)) throw new HistoryGone();
            mark(projectId, "restoring");
        });
        step.accept("restoring");
        boolean complete = true;
        for (String name : kept(projectId)) {
            Path kept = store.keptRoot(projectId).resolve(name), main = store.path(projectId, name);
            boolean keptIntact = intact(kept, name);
            if (!keptIntact && !intact(main, name)) {
                log.error("Neither copy of a version object is readable: project={}, object={}", projectId, name);
                complete = false;
                continue;
            }
            locked(projectId, () -> {
                if (!exists(kept)) throw new HistoryGone();
                // Two names of one file: the clone was never put in place, and a rename would do nothing.
                if (!keptIntact || (exists(main) && Files.isSameFile(kept, main))) {
                    Files.delete(kept);
                } else {
                    Files.createDirectories(main.getParent());
                    Files.move(kept, main, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    sync(main.getParent());
                }
            });
            step.accept("put back");
        }
        if (complete) finish(projectId);
        return complete;
    }

    /** Removes the notes of a run whose old copies are all gone. */
    public void finish(long projectId) throws IOException {
        locked(projectId, () -> {
            Path root = store.keptRoot(projectId);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
            if (!kept(projectId).isEmpty()) throw new IOException("Old copies are still here");
            // No old copy is left, so after a crash in between any remaining note leads back to here.
            try (var files = Files.list(root)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(root);
            sync(root.getParent());
        });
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
        Files.setLastModifiedTime(clone, Files.getLastModifiedTime(old));
        return true;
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
    private static void sync(Path path) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
    }
}
